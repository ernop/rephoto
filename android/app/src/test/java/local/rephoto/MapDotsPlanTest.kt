package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Test

class MapDotsPlanTest {
    @Test
    fun emptyClears() {
        assertEquals(DotsPlan(DotsAction.CLEAR), planDotsUpdate(emptySet(), setOf("a"), hasFile = true))
    }

    @Test
    fun identicalSetReusesExistingFile() {
        val shas = setOf("a", "b", "c")
        assertEquals(DotsPlan(DotsAction.REUSE), planDotsUpdate(shas, shas, hasFile = true))
        assertEquals(DotsPlan(DotsAction.REWRITE), planDotsUpdate(shas, shas, hasFile = false))
    }

    @Test
    fun smallRemovalFiltersImmediatelyThenDebouncesRewrite() {
        val cached = setOf("a", "b", "c", "d")
        val current = setOf("a", "c")
        assertEquals(
            DotsPlan(DotsAction.FILTER_THEN_REWRITE, setOf("b", "d")),
            planDotsUpdate(current, cached, hasFile = true, maxFilter = 4),
        )
    }

    @Test
    fun largeRemovalOrAdditionRewritesImmediately() {
        val cached = setOf("a", "b", "c", "d")
        assertEquals(DotsPlan(DotsAction.REWRITE), planDotsUpdate(setOf("a"), cached, hasFile = true, maxFilter = 2))
        assertEquals(DotsPlan(DotsAction.REWRITE), planDotsUpdate(setOf("a", "b", "c", "e"), cached, hasFile = true, maxFilter = 4))
    }
}
