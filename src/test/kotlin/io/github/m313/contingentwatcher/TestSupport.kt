package io.github.m313.contingentwatcher

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.github.m313.contingentwatcher.core.QuotaSnapshot
import io.github.m313.contingentwatcher.core.QuotaUnit
import io.github.m313.contingentwatcher.core.Time
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import java.time.ZoneId

const val DAY = 86_400_000L
const val HOUR = 3_600_000L

/** Like JavaScript's Date.UTC with 0-based months. */
fun dateUtc(y: Int, m0: Int, d: Int, h: Int = 0, min: Int = 0): Long = Time.utcDate(y, m0 + 1, d, h, min)

/** Like `new Date(y, m0, d, h).getTime()` (local time). */
fun dateLocal(y: Int, m0: Int, d: Int, h: Int = 0): Long =
    java.time.LocalDateTime.of(y, m0 + 1, d, h, 0).atZone(Time.zone).toInstant().toEpochMilli()

fun json(s: String): JsonElement = JsonParser.parseString(s)

fun close(actual: Double, expected: Double, eps: Double = 1e-6) =
    assertTrue("$actual !~ $expected", Math.abs(actual - expected) < eps)

fun snap(
    used: Double,
    now: Long,
    entitlement: Double = 300.0,
    resetDate: String = "2026-12-01T00:00:00.000Z",
    unlimited: Boolean = false,
    overagePermitted: Boolean = false,
    overageCount: Double = 0.0,
    remaining: Double = maxOf(0.0, entitlement - used),
) = QuotaSnapshot(
    entitlement = entitlement,
    used = used,
    remaining = remaining,
    unlimited = unlimited,
    overagePermitted = overagePermitted,
    overageCount = overageCount,
    resetDate = resetDate,
    unit = QuotaUnit.REQUESTS,
    quotaId = "premium_interactions",
    fetchedAt = now,
)

/** Runs fn with Time.zone set to the given zone (like TZ=… in the VS Code tests). */
fun <T> withZone(id: String, fn: () -> T): T {
    val prev = Time.zone
    Time.zone = ZoneId.of(id)
    try {
        return fn()
    } finally {
        Time.zone = prev
    }
}

/** Expectations hand-computed for UTC days: work days are local days, so pin the zone. */
abstract class UtcZoneTest {
    private var prev: ZoneId = Time.zone

    @Before fun pinUtc() {
        prev = Time.zone
        Time.zone = ZoneId.of("UTC")
    }

    @After fun restoreZone() {
        Time.zone = prev
    }
}

val ALL_DAYS: List<Int> = emptyList()
val WEEKDAYS: List<Int> = listOf(1, 2, 3, 4, 5)
