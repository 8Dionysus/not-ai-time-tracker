package dev.notai.tracker.android.analysis

import dev.notai.tracker.Card
import dev.notai.tracker.Classification
import dev.notai.tracker.Clock
import dev.notai.tracker.Dataset
import dev.notai.tracker.Filter
import dev.notai.tracker.Measurement
import dev.notai.tracker.Moment
import dev.notai.tracker.Report
import dev.notai.tracker.ReportAnalysisContext
import dev.notai.tracker.ReportRow
import dev.notai.tracker.Scope
import dev.notai.tracker.Segment
import dev.notai.tracker.StateStore
import dev.notai.tracker.Tracker
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SubscriptionAnalysisTest {
    private val scopes = setOf("chatgpt.tokens.use.direct", "resource.invoke")
    private fun grant(binding: String = "revision-1", expiresAt: Long = 2000L,
                      scopes: Set<String> = this.scopes, models: Set<String> = setOf("catalog-model")) =
        PlanAccess.Granted(binding, expiresAt, scopes, models)

    private class FakeProvider(var current: PlanAccess) : ChatGptPlanProvider {
        data class Call(val binding: String, val model: String, val text: String)
        val calls = mutableListOf<Call>()
        var fail = false
        var cancel = false
        override fun access() = current
        override suspend fun complete(binding: String, model: String, text: String): String {
            calls += Call(binding, model, text)
            if (cancel) throw CancellationException("synthetic")
            if (fail) error("do-not-leak-provider-details")
            return "synthetic response"
        }
    }

    @Test fun disabledIdentityOnlyMissingScopeExpiredAndUnknownModelFailClosed() {
        val default = SubscriptionAnalysis()
        assertTrue(default.availableModels().isEmpty())
        assertNull(default.prepare("catalog-model", "hello"))
        val provider = FakeProvider(PlanAccess.IdentityOnly)
        val feature = SubscriptionAnalysis(provider) { 1000 }
        for (access in listOf(
            PlanAccess.IdentityOnly,
            grant(scopes = setOf("resource.invoke")),
            grant(scopes = setOf("chatgpt.tokens.use.direct")),
            grant(expiresAt = 1000),
            grant(binding = ""),
            grant(models = setOf("bad\nmodel")),
        )) {
            provider.current = access
            assertTrue(feature.availableModels().isEmpty())
            assertNull(feature.prepare("catalog-model", "hello"))
        }
        provider.current = grant()
        assertEquals(setOf("catalog-model"), feature.availableModels())
        assertNull(feature.prepare("unknown-model", "hello"))
        assertTrue(provider.calls.isEmpty())
    }

    @Test fun questionOnlyAndExactPreviewApprovalOneUse() = runBlocking {
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        val prompt = "Подскажи, как лучше распределить время?"
        val preview = checkNotNull(feature.prepare("catalog-model", prompt))
        assertEquals(prompt, preview.text)
        assertTrue(provider.calls.isEmpty())
        val denied = feature.send(preview) { false }
        assertSame(AnalysisResult.Declined, denied)
        assertTrue(provider.calls.isEmpty())
        assertSame(AnalysisResult.AlreadyUsed, feature.send(preview) { true })
        val second = checkNotNull(feature.prepare("catalog-model", prompt, report()))
        val response = feature.send(second) { shown ->
            assertSame(second, shown)
            assertTrue(shown.text.contains("\"recordedMs\":3000"))
            true
        }
        assertEquals("synthetic response", (response as AnalysisResult.Completed).text)
        assertEquals(FakeProvider.Call("revision-1", second.model, second.text), provider.calls.single())
    }

    @Test fun crossOwnerAndAccountChangeDuringApprovalPreventTransmission() = runBlocking {
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        val foreign = SubscriptionAnalysis(provider) { 1000 }
        val preview = checkNotNull(feature.prepare("catalog-model", "hello"))
        assertSame(AnalysisResult.Changed, foreign.send(preview) { error("must not prompt") })
        assertSame(AnalysisResult.Changed, feature.send(preview) {
            provider.current = grant(binding = "revision-2"); true
        })
        assertTrue(provider.calls.isEmpty())
    }

    @Test fun expiredOrRemovedModelDuringApprovalPreventTransmission() = runBlocking {
        var now = 1000L
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { now }
        val preview = checkNotNull(feature.prepare("catalog-model", "hello"))
        assertSame(AnalysisResult.Changed, feature.send(preview) { now = 2000; true })
        now = 1000
        val second = checkNotNull(feature.prepare("catalog-model", "hello"))
        assertSame(AnalysisResult.Changed, feature.send(second) {
            provider.current = grant(models = setOf("different")); true
        })
        assertTrue(provider.calls.isEmpty())
    }

    @Test fun repeatedAndConcurrentSubmissionDoesNotDuplicateCalls() = runBlocking {
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        val preview = checkNotNull(feature.prepare("catalog-model", "hello"))
        val approvalShown = CompletableDeferred<Unit>()
        val approvalAnswer = CompletableDeferred<Boolean>()
        val first = async { feature.send(preview) {
            approvalShown.complete(Unit); approvalAnswer.await()
        } }
        approvalShown.await()
        val others = List(11) { async { feature.send(preview) { error("duplicate prompt") } } }.awaitAll()
        assertTrue(provider.calls.isEmpty())
        approvalAnswer.complete(true)
        assertTrue(first.await() is AnalysisResult.Completed)
        assertEquals(11, others.count { it == AnalysisResult.AlreadyUsed })
        assertEquals(1, provider.calls.size)
    }

    @Test fun failuresAreOpaqueAndNoAutomaticRetryCancellationPropagates() = runBlocking {
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        val preview = checkNotNull(feature.prepare("catalog-model", "hello"))
        provider.fail = true
        assertSame(AnalysisResult.Failed, feature.send(preview) { true })
        assertSame(AnalysisResult.AlreadyUsed, feature.send(preview) { true })
        provider.cancel = true
        val next = checkNotNull(feature.prepare("catalog-model", "hello"))
        try {
            feature.send(next) { true }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertSame(AnalysisResult.AlreadyUsed, feature.send(next) { true })
        }
        assertEquals(2, provider.calls.size)
    }

    @Test fun exactPreviewIsBoundedByUtf8BytesAndLabelsNeedSelectedReport() {
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        assertThrows(IllegalArgumentException::class.java) {
            feature.prepare("catalog-model", "Я".repeat(20_000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            feature.prepare("catalog-model", "hello", includeActivityLabels = true)
        }
        assertTrue(provider.calls.isEmpty())
    }

    @Test fun reportProjectionAvoidsPrivateFieldsAndKeepsSameNameGroupsDistinct() {
        val source = report()
        val summary = ReportAnalysisContext.build(source)
        val obj = Json.parseToJsonElement(summary).jsonObject
        assertEquals(3000L, obj.getValue("recordedMs").jsonPrimitive.content.toLong())
        assertEquals("1", obj.getValue("unresolvedSegmentsExcluded").jsonPrimitive.content)
        assertEquals("true", obj.getValue("filtered").jsonPrimitive.content)
        assertEquals("true", obj.getValue("incomplete").jsonPrimitive.content)
        assertFalse(obj.containsKey("activities"))
        val named = ReportAnalysisContext.build(source, includeActivityLabels = true)
        val groups = Json.parseToJsonElement(named).jsonObject.getValue("activities").jsonArray
        assertEquals(listOf(1000L,2000L), groups.map { it.jsonObject.getValue("recordedMs").jsonPrimitive.content.toLong() })
        assertEquals(listOf("Label A","Label A"), groups.map { it.jsonObject.getValue("historicalLabel").jsonPrimitive.content })
        assertEquals(named, ReportAnalysisContext.build(source.copy(rows = source.rows.reversed()), true))
        for (privateValue in listOf("card-secret","type-secret","session-secret","segment-secret",
                "note-secret","tag-secret","detail-secret","filter-secret","measurement-secret","Asia/Tokyo","2026-10-16")) {
            assertFalse(privateValue, summary.contains(privateValue))
            assertFalse(privateValue, named.contains(privateValue))
        }
        assertFalse(summary.contains("Label A"))
    }

    @Test fun selectedRealTrackerReportDoesNotMutateOfflineTimerData() = runBlocking {
        val data = MutableStateFlow(Dataset())
        var transactions = 0
        val store = object : StateStore {
            override fun read() = data.value
            override val changes = data
            override fun <T> transaction(block: (Dataset) -> Pair<Dataset, T>): T {
                transactions++
                val (next, result) = block(data.value)
                data.value = next
                return result
            }
        }
        val now = Instant.parse("2026-10-16T12:00:00Z").toEpochMilli()
        val tracker = Tracker(store, Clock { Moment(now, 100_000, "boot") })
        val card = Card("known-card", "Work activity")
        tracker.saveCard(tracker.snapshot().token, card)
        tracker.manual(tracker.snapshot().token, now - 60_000, now - 30_000, card.classification(), "private actual note")
        tracker.start(tracker.snapshot().token, card.classification())
        val selected = tracker.view().report(now - 60_000, now)
        val before = tracker.data()
        val transactionCount = transactions
        val provider = FakeProvider(grant())
        val feature = SubscriptionAnalysis(provider) { 1000 }
        val draft = checkNotNull(feature.prepare("catalog-model", "Analyze", selected))
        assertFalse(draft.text.contains("private actual note"))
        assertFalse(draft.text.contains("known-card"))
        assertTrue(feature.send(draft) { true } is AnalysisResult.Completed)
        assertEquals(before, tracker.data())
        assertEquals(transactionCount, transactions)
    }

    private fun report(): Report {
        val start = Instant.parse("2026-10-16T00:00:00Z").toEpochMilli()
        val a = Classification(cardId = "card-secret-a", name = "Label A", activityTypeId = "type-secret",
            details = mapOf("key" to "detail-secret"), tags = setOf("tag-secret"))
        val b = a.copy(cardId = "card-secret-b")
        return Report(start,start + 86_400_000,start + 3_000,"Asia/Tokyo",
            listOf(
                ReportRow("segment-secret-a","session-secret-a",start,start + 1000,1000,a,"note-secret-a"),
                ReportRow("segment-secret-b","session-secret-b",start + 1000,start + 3000,2000,b,"note-secret-b"),
            ), listOf(Segment("segment-secret-unknown","session-secret-a",start,uncertain = true)),
            listOf(Measurement("measurement-secret","field-secret",1,"unit-secret",Scope.SESSION,"session-secret-a",42L)),
            3000,1,setOf(LocalDate.parse("2026-10-16")),true,
            unresolvedSessionNotes = mapOf("session-secret-a" to "note-secret-unresolved"),
            filter = Filter(tags = setOf("filter-secret")))
    }
}
