package com.parallelarc.jarvis.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MetaBackgroundConfigTest {
    @Test fun onlyExplicitBooleanFlagsCanBeChanged() {
        val unknown = "unknown.prefetch"
        val params = (OPTIONAL_META_FLAGS + unknown).associateWith { McParam(it, 1, 0, false) }
        val values = params.mapValues { true }
        val updated = withoutMetaBackgroundJobs(params, values)
        for (flag in OPTIONAL_META_FLAGS) assertEquals(flag, false, updated[flag])
        assertEquals(true, updated[unknown])
        assertEquals(values.keys, updated.keys)
        assertSame(updated, withoutMetaBackgroundJobs(params, updated))
    }

    @Test fun missingSchemaAndDifferentTypesAreLeftAlone() {
        val key = "hn_instagram.enable_reels_prefetch_job"
        val params = mapOf(key to McParam(key, 1, 0, false))
        val on = mapOf(key to true)
        val number = mapOf(key to 1L)
        assertSame(on, withoutMetaBackgroundJobs(emptyMap(), on))
        assertSame(on, withoutMetaBackgroundJobs(mapOf(key to McParam(key, 2, 0, false)), on))
        assertSame(number, withoutMetaBackgroundJobs(params, number))
        assertEquals(emptyMap<String, Any>(), withoutMetaBackgroundJobs(params, emptyMap()))
    }
}
