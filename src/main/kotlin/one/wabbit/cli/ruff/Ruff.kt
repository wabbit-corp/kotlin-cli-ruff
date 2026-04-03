package one.wabbit.cli.ruff

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.io.files.Path as KxPath
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import one.wabbit.exec.EnvPolicy
import one.wabbit.exec.Exec
import one.wabbit.exec.ExecError
import one.wabbit.exec.ExecException
import one.wabbit.exec.ExecResult
import one.wabbit.exec.ExecSpec
import one.wabbit.exec.ExitPolicy
import one.wabbit.exec.ShutdownPolicy
import one.wabbit.exec.TextEncoding

/**
 * Typed wrapper for `ruff check`.
 *
 * Design goals (same philosophy as the cloc wrapper):
 * * Always uses JSON output for machine-readability.
 * * Treats exit code 1 ("violations") as a *normal* outcome, not an exception.
 * * Treats exit code 2 ("abnormal termination") as an exception.
 * * Provides both blocking and suspend APIs.
 *
 * Escape hatch:
 * * CheckRequest.extraOptions: pass-through args for anything not modeled.
 */
object Ruff {
    private fun Config.textEncoding(): TextEncoding = TextEncoding.Named(charset.name())


    // ---------------- Model --------------------------------------------------------------------
    data class Config(
        val executable: String = "ruff",
        val cwd: Path? = null,
        val env: EnvPolicy = EnvPolicy.Inherit(),
        val charset: Charset = StandardCharsets.UTF_8,

        /**
         * JSON parser for Ruff output.
         *
         * Defaults to ignoreUnknownKeys for forward compatibility: Ruff adds fields over time.
         */
        val json: Json = Json { ignoreUnknownKeys = true },

        /** Overall runner timeout. Null = no timeout. */
        val timeout: Duration? = null,

        /**
         * Ruff JSON can be large (many findings). If stdout is truncated, JSON is invalid,
         * so the default is to KillProcess on overflow (configured in the ExecSpec).
         */
        val stdoutMaxBytes: Int = 32 * 1024 * 1024,
        val stderrMaxBytes: Int = 4 * 1024 * 1024,

        /**
         * `ruff check --quiet` suppresses some non-essential output. With JSON output it *should*
         * already be clean, but `--quiet` is still a useful "don't be creative" flag.
         */
        val quiet: Boolean = true,

        /** Default exclude behavior even for explicit paths. */
        val forceExclude: Boolean = true,

        val shutdown: ShutdownPolicy = ShutdownPolicy.TerminateThenKillTree(),
        val cleanupTimeout: Duration = 2.seconds,
        ) {
        init {
            require(stdoutMaxBytes > 0) { "stdoutMaxBytes must be > 0" }
            require(stderrMaxBytes > 0) { "stderrMaxBytes must be > 0" }
        }
    }

    sealed interface Input {
        /** Check the given paths (files/dirs). */
        data class Paths(val include: List<Path>) : Input

        /**
         * Check source from stdin.
         *
         * Ruff idiom:
         *   ruff check --stdin-filename <path> ... -
         */
        data class Stdin(
            val text: String,
            val stdinFilename: String,
        ) : Input
    }

    enum class FixMode {
        /** Do not apply fixes (we also pass `--no-fix` for determinism). */
        NONE,
        /** Apply safe fixes. */
        FIX,
        /** Apply fixes, including unsafe ones (requires `--unsafe-fixes`). */
        UNSAFE_FIXES,
    }

    data class CheckRequest(
        val input: Input,
        /** Override the config's default per-call. */
        val timeout: Duration? = null,

        /** Optional config file (pyproject.toml / ruff.toml / etc). */
        val configFile: Path? = null,

        /** Selection controls (subset; escape hatch exists). */
        val select: Set<String> = emptySet(),
        val ignore: Set<String> = emptySet(),
        val extendSelect: Set<String> = emptySet(),
        val extendIgnore: Set<String> = emptySet(),

        /** Exclusions (subset). */
        val exclude: Set<String> = emptySet(),
        val extendExclude: Set<String> = emptySet(),

        /**
         * Apply fixes. Default NONE.
         *
         * Note: Ruff can output per-diagnostic "fix" metadata in JSON (when applicable),
         * but this wrapper does not attempt to count how many fixes were applied.
         */
        val fix: FixMode = FixMode.NONE,

        /**
         * Pass-through args for rare flags we didn't model
         * (e.g. `--preview`, `--target-version=py312`, `--line-length=88`, `--respect-gitignore`, etc).
         */
        val extraOptions: List<String> = emptyList(),
    )

    @Serializable
    data class Position(
        val row: Int,
        val column: Int,
    )

    @Serializable
    data class FixEdit(
        val content: String,
        val location: Position,
        @SerialName("end_location") val endLocation: Position,
    )

    /**

     * Ruff "fix" metadata.
     *
     * This intentionally supports both:
     * * older shape: { message, content, location, end_location }
     * * newer shape: { message, edits: [ ... ] }
     *
     * Fields are optional because fix can be null and/or partially present depending on Ruff version.
     */
    @Serializable
    data class Fix(
        val message: String? = null,

        /** Optional in newer versions; when present, usually "safe"/"unsafe"/etc. */
        val applicability: String? = null,

        /** Newer shape. */
        val edits: List<FixEdit> = emptyList(),

        /** Legacy shape (pre-edits). */
        val content: String? = null,
        val location: Position? = null,
        @SerialName("end_location") val endLocation: Position? = null,
    )

    @Serializable
    data class Diagnostic(
        val filename: String,
        val message: String,

        /** Lint code like "F401" or "E501". Can be null in some toolchain edge cases. */
        val code: String? = null,

        val location: Position,
        @SerialName("end_location") val endLocation: Position,

        /** Jupyter/Notebook cell index, if applicable. */
        val cell: Int? = null,

        /** Location of `noqa` comment if suppression applies; Ruff emits this in JSON. */
        @SerialName("noqa_row") val noqaRow: Int? = null,

        /** Documentation URL for the rule, when Ruff provides it. */
        val url: String? = null,

        val fix: Fix? = null,
    )

    data class Report(
        val diagnostics: List<Diagnostic>,
        val stderr: String?,
        val exec: ExecResult,
        val rawJson: String,
    ) {
        /** Ruff exit code (0 clean, 1 violations). Exit code 2 is treated as failure and throws. */
        val exitCode: Int get() = exec.exitCode.value

        val ok: Boolean get() = exitCode == 0
        val hasViolations: Boolean get() = diagnostics.isNotEmpty() || exitCode == 1
        val total: Int get() = diagnostics.size
    }

    sealed interface Failure {
        val message: String
        val cause: Throwable?

        data class NotInstalled(
            val executable: String,
            override val cause: Throwable?,
        ) : Failure {
            override val message: String = "ruff not installed or not runnable: $executable"
        }

        data class ExecFailed(val error: ExecError) : Failure {
            override val message: String = error.message
            override val cause: Throwable? = error.cause
        }

        /**
         * Ruff exited with "abnormal termination" (exit code 2).
         *
         * This typically means: invalid CLI args, invalid config, I/O errors, or an internal error.
         */
        data class AbnormalExit(
            val exitCode: Int,
            val stdout: String,
            val stderr: String?,
            val exec: ExecResult,
        ) : Failure {
            override val message: String = "ruff check terminated abnormally (exit=$exitCode)"
            override val cause: Throwable? = null
        }

        data class InvalidJson(
            val stdout: String,
            val stderr: String?,
            override val cause: Throwable?,
        ) : Failure {
            override val message: String = "ruff returned invalid JSON"
        }
    }

    class RuffException(val failure: Failure) : RuntimeException(failure.message, failure.cause)

    // ---------------- Probe --------------------------------------------------------------------

    data class Probe(
        val installed: Boolean,
        val version: String? = null,
        val error: ExecError? = null,
        val stderr: String? = null,
    )

    private fun probeSpec(config: Config): ExecSpec =
        ExecSpec(
            argv = listOf(config.executable, "--version"),
            cwd = config.cwd?.let { KxPath(it.toString()) },
            env = config.env,
            stdin = ExecSpec.Input.None,
            stdout =
                ExecSpec.StdoutSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = 64 * 1024,
                        keep = ExecSpec.Keep.Head,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            stderr =
                ExecSpec.StderrSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = 64 * 1024,
                        keep = ExecSpec.Keep.Tail,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            timeout = 2.seconds,
            shutdown = ShutdownPolicy.KillTree,
            cleanupTimeout = config.cleanupTimeout,
            exitPolicy = ExitPolicy.Return,
        )

    private fun mapProbeExecException(e: ExecException, config: Config): Probe {
        val stderr = e.error.captures?.stderr?.text(config.textEncoding(), trimLineEndings = false)
        return when (e.error) {
            is ExecError.SpawnFailed ->
                Probe(installed = false, error = e.error, stderr = stderr)
            else ->
                Probe(installed = true, error = e.error, stderr = stderr)
        }
    }

    suspend fun probe(
        config: Config = Config(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Probe = try {
        val r = Exec.exec(probeSpec(config), ioDispatcher = ioDispatcher)
        val ver = r.stdout?.text(config.textEncoding())?.trim()?.ifBlank { null }
        val err = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        Probe(installed = true, version = ver, error = null, stderr = err)
    } catch (e: ExecException) {
        mapProbeExecException(e, config)
    }

    fun probeBlocking(config: Config = Config()): Probe = try {
        val r = Exec.execBlocking(probeSpec(config))
        val ver = r.stdout?.text(config.textEncoding())?.trim()?.ifBlank { null }
        val err = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        Probe(installed = true, version = ver, error = null, stderr = err)
    } catch (e: ExecException) {
        mapProbeExecException(e, config)
    }

    // ---------------- Check --------------------------------------------------------------------

    fun checkBlocking(request: CheckRequest, config: Config = Config()): Report {
        val spec = buildCheckSpec(request, config)
        val r =
            try {
                Exec.execBlocking(spec)
            } catch (e: ExecException) {
                throw mapExecException(e, config)
            }
        return parseReportFromExecResult(r, config)
    }

    suspend fun check(
        request: CheckRequest,
        config: Config = Config(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Report {
        val spec = buildCheckSpec(request, config)
        val r =
            try {
                Exec.exec(spec, ioDispatcher = ioDispatcher)
            } catch (e: ExecException) {
                throw mapExecException(e, config)
            }
        return parseReportFromExecResult(r, config)
    }

    // ---------------- Implementation -----------------------------------------------------------

    private fun mapExecException(e: ExecException, config: Config): RuffException =
        when (e.error) {
            is ExecError.SpawnFailed ->
                RuffException(Failure.NotInstalled(config.executable, e.error.cause))
            else ->
                RuffException(Failure.ExecFailed(e.error))
        }

    private fun buildCheckSpec(request: CheckRequest, config: Config): ExecSpec {
        validateRequestOrThrow(request)

        val argv = buildCheckArgv(request, config)
        val stdin: ExecSpec.Input =
            when (val input = request.input) {
                is Input.Paths -> ExecSpec.Input.None
                is Input.Stdin -> ExecSpec.Input.Text(input.text, config.textEncoding())
            }

        return ExecSpec(
            argv = argv,
            cwd = config.cwd?.let { KxPath(it.toString()) },
            env = config.env,
            stdin = stdin,
            stdout =
                ExecSpec.StdoutSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = config.stdoutMaxBytes,
                        keep = ExecSpec.Keep.Head,
                        overflow = ExecSpec.OverflowPolicy.KillProcess,
                    )
                ),
            stderr =
                ExecSpec.StderrSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = config.stderrMaxBytes,
                        keep = ExecSpec.Keep.Tail,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            timeout = request.timeout ?: config.timeout,
            shutdown = config.shutdown,
            cleanupTimeout = config.cleanupTimeout,
            // IMPORTANT: exit code 1 is "violations found", not a runner failure.
            exitPolicy = ExitPolicy.Return,
        )
    }

    private fun validateRequestOrThrow(request: CheckRequest) {
        when (val input = request.input) {
            is Input.Paths -> require(input.include.isNotEmpty()) { "input.paths.include must not be empty" }
            is Input.Stdin -> require(input.stdinFilename.isNotBlank()) { "input.stdin.stdinFilename must not be blank" }
        }
    }

    private fun buildCheckArgv(request: CheckRequest, config: Config): List<String> {
        val argv = mutableListOf<String>()
        argv += config.executable
        argv += "check"

        // Deterministic output.
        argv += listOf("--output-format", "json")
        if (config.quiet) argv += "--quiet"

        // Exclude semantics.
        if (config.forceExclude) argv += "--force-exclude"
        if (request.exclude.isNotEmpty()) argv += listOf("--exclude", request.exclude.joinToString(","))
        if (request.extendExclude.isNotEmpty()) argv += listOf("--extend-exclude", request.extendExclude.joinToString(","))

        // Selection semantics.
        if (request.select.isNotEmpty()) argv += listOf("--select", request.select.joinToString(","))
        if (request.ignore.isNotEmpty()) argv += listOf("--ignore", request.ignore.joinToString(","))
        if (request.extendSelect.isNotEmpty()) argv += listOf("--extend-select", request.extendSelect.joinToString(","))
        if (request.extendIgnore.isNotEmpty()) argv += listOf("--extend-ignore", request.extendIgnore.joinToString(","))

        // Fix behavior (explicitly pass --no-fix unless requested, to avoid config-driven surprises).
        when (request.fix) {
            FixMode.NONE -> argv += "--no-fix"
            FixMode.FIX -> argv += "--fix"
            FixMode.UNSAFE_FIXES -> {
                argv += "--fix"
                argv += "--unsafe-fixes"
            }
        }

        request.configFile?.let { argv += listOf("--config", it.toString()) }

        // Escape hatch.
        if (request.extraOptions.isNotEmpty()) argv += request.extraOptions

        // Input.
        when (val input = request.input) {
            is Input.Paths -> {
                argv += input.include.map { it.toString() }
            }
            is Input.Stdin -> {
                argv += listOf("--stdin-filename", input.stdinFilename)
                argv += "-" // tells Ruff to read from stdin
            }
        }

        return argv

    }

    private fun parseReportFromExecResult(r: ExecResult, config: Config): Report {
        val stdout0 = r.stdout?.text(config.textEncoding(), trimLineEndings = false) ?: ""
        val stderr = r.stderr?.text(config.textEncoding(), trimLineEndings = false)

        // Ruff exit codes:
        // 0 = no violations
        // 1 = violations found
        // 2 = abnormal termination (treat as failure)
        val exit = r.exitCode.value
        if (exit == 2) {
            throw RuffException(
                Failure.AbnormalExit(
                    exitCode = exit,
                    stdout = stdout0,
                    stderr = stderr,
                    exec = r,
                )
            )
        }

        val stdout = stdout0.trim()
        val diags: List<Diagnostic> =
            if (stdout.isBlank()) {
                emptyList()
            } else {
                try {
                    config.json.decodeFromString(ListSerializer(Diagnostic.serializer()), stdout)
                } catch (t: Throwable) {
                    throw RuffException(Failure.InvalidJson(stdout = stdout0, stderr = stderr, cause = t))
                }
            }

        return Report(
            diagnostics = diags,
            stderr = stderr,
            exec = r,
            rawJson = stdout0,
        )
    }
}
