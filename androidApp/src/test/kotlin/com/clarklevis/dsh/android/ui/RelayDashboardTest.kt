package com.clarklevis.dsh.android.ui
import org.junit.Assert.*
import org.junit.Test

class RelayDashboardTest {
    @Test fun balanceUsesAccountValues() {
        val result = parseRelayBalance("""{"balance_usd":3.95,"used_usd":0.05}""")
        assertEquals(3.95,result.balance,0.00001)
        assertEquals(0.05,result.used,0.00001)
    }
    @Test fun usageFiltersDateAndFailuresAndConvertsQuota() {
        val result = parseRelaySpend("""{"success":true,"data":[{"type":2,"created_at":100,"model_name":"deepseek","quota":1500,"prompt_tokens":1000,"completion_tokens":12,"other":"{\"cache_tokens\":990}"},{"type":5,"created_at":100,"model_name":"deepseek","quota":500000},{"type":2,"created_at":99,"model_name":"old","quota":500000}]}""",100)
        assertFalse(result.partial)
        val row=result.models.single()
        assertEquals("deepseek",row.model)
        assertEquals(0.003,row.cost,0.000001)
        assertEquals(990L,row.cached)
        assertEquals(1,row.requests)
    }
    @Test fun invalidApiResponseFailsClosed() {
        assertTrue(runCatching { parseRelaySpend("""{"success":false,"message":"invalid"}""",0) }.isFailure)
        assertTrue(runCatching { parseRelayBalance("""{"error":{}}""") }.isFailure)
    }
}
