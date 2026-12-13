package com.lumina.connectivity.resolver

import kotlin.test.Test
import kotlin.test.assertEquals

class PairedRouteContractTest {
    @Test
    fun nativeRouteOrder() {
        val fixture = checkNotNull(javaClass.getResource("/paired-routes.txt"))
        fixture.readText().lineSequence().filterNot { it.isBlank() || it.startsWith('#') }.forEach { line ->
            val (saved, nearby, expected) = line.split('|').map { column ->
                column.split(',').filter(String::isNotEmpty)
            }
            assertEquals(expected, pairedRouteCandidates(saved, nearby), line)
        }
    }
}
