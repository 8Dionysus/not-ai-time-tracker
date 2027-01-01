package dev.notai.tracker.android.analysis

import dev.notai.tracker.Report
import dev.notai.tracker.ReportAnalysisContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * App-level boundary for a future officially supported native ChatGPT-plan session.
 * Identity login is NOT a plan grant. There is no registered native provider in
 * the shipping/preview application yet: default construction is disabled.
 * No storage, network permission, timer mutation, endpoint, or credential access.
 */
internal sealed interface PlanAccess {
    data object Unavailable : PlanAccess
    data object IdentityOnly : PlanAccess

    /** Non-secret binding, replaced on sign-out/account change. Not a bearer token. */
    class Granted(
        val binding: String,
        val expiresAtMs: Long,
        scopes: Set<String>,
        models: Set<String>,
    ) : PlanAccess {
        val scopes: Set<String> = scopes.toSet()
        val models: Set<String> = models.toSet()
    }
}

internal interface ChatGptPlanProvider {
    /** Inspect the locally verified native plan grant and model catalog, no network. */
    fun access(): PlanAccess

    /**
     * Future adapter must atomically re-check the exact binding, expiry, scopes and
     * model against the verified session it uses, and fail closed on a mismatch.
     * Transmit only [text], for [model]. Never attach history/analytics or retry.
     */
    suspend fun complete(binding: String, model: String, text: String): String
}

private object UnavailableProvider : ChatGptPlanProvider {
    override fun access(): PlanAccess = PlanAccess.Unavailable
    override suspend fun complete(binding: String, model: String, text: String): String =
        error("Native ChatGPT plan access not configured")
}

internal sealed interface AnalysisResult {
    data object Unavailable : AnalysisResult
    data object Changed : AnalysisResult
    data object Declined : AnalysisResult
    data object AlreadyUsed : AnalysisResult
    data object Failed : AnalysisResult
    class Completed(val text: String) : AnalysisResult
}

/** The exact one-shot payload to be displayed and approved; not a mutable report handle. */
internal class AnalysisPreview internal constructor(
    internal val owner: Any,
    internal val binding: String,
    val model: String,
    val text: String,
) {
    internal val used = AtomicBoolean(false)
}

internal class SubscriptionAnalysis(
    private val provider: ChatGptPlanProvider = UnavailableProvider,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val owner = Any()

    fun availableModels(): Set<String> = eligibleGrant()?.models?.toSet().orEmpty()

    /**
     * The caller must supply the selected report deliberately; omission sends no
     * report context at all. The user previews the exact String that could leave
     * the device. No report is retained or recomputed after confirmation.
     */
    fun prepare(
        model: String,
        question: String,
        selectedReport: Report? = null,
        includeActivityLabels: Boolean = false,
    ): AnalysisPreview? {
        require(question.isNotBlank() && question.length <= MAX_REQUEST_BYTES)
        require(!includeActivityLabels || selectedReport != null)
        val grant = eligibleGrant()?.takeIf { model in it.models } ?: return null
        val text = if (selectedReport == null) question else
            question + "\n\nSelected tracker report (read-only JSON):\n" +
                ReportAnalysisContext.build(selectedReport, includeActivityLabels)
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) {
            "Request exceeds preview limit"
        }
        return AnalysisPreview(owner, grant.binding, model, text)
    }

    /**
     * Only an explicit positive answer for this exact payload can invoke a model.
     * A declined/failed/expired preview cannot be retried; prepare a fresh one.
     * A completed reply is returned in memory. No storage is mutated.
     */
    suspend fun send(
        preview: AnalysisPreview,
        approve: suspend (AnalysisPreview) -> Boolean,
    ): AnalysisResult {
        if (preview.owner !== owner) return AnalysisResult.Changed
        if (!preview.used.compareAndSet(false, true)) return AnalysisResult.AlreadyUsed
        if (!sameGrant(preview)) return AnalysisResult.Unavailable
        return try {
            currentCoroutineContext().ensureActive()
            if (!approve(preview)) return AnalysisResult.Declined
            currentCoroutineContext().ensureActive()
            if (!sameGrant(preview)) return AnalysisResult.Changed
            // Provider rechecks the binding atomically before consuming the token.
            AnalysisResult.Completed(provider.complete(preview.binding, preview.model, preview.text))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not leak provider exception text (which may include private data).
            AnalysisResult.Failed
        }
    }

    private fun sameGrant(preview: AnalysisPreview): Boolean =
        eligibleGrant()?.let { it.binding == preview.binding && preview.model in it.models } == true

    private fun eligibleGrant(): PlanAccess.Granted? = try {
        (provider.access() as? PlanAccess.Granted)?.takeIf {
            it.binding.isNotBlank() && nowMs() < it.expiresAtMs &&
                DIRECT_SCOPE in it.scopes && INVOKE_SCOPE in it.scopes &&
                it.models.isNotEmpty() && it.models.all { model ->
                    model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)
                }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val MAX_REQUEST_BYTES = 32_768
        const val DIRECT_SCOPE = "chatgpt.tokens.use.direct"
        const val INVOKE_SCOPE = "resource.invoke"
    }
}
