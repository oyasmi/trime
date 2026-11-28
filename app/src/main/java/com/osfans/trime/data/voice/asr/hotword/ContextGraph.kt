/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr.hotword

import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

/**
 * Aho-Corasick context graph for CTC hotword biasing (VOC-4) and hint protection (HINT-1).
 * Immutable once constructed. Ported from voice-typer `ContextGraph.cs`.
 */
internal class ContextGraph(
    sequences: Iterable<IntArray>,
    perTokenBias: Double,
    maxScoredDepth: Int,
) {
    data class State(
        val node: Int,
        val committed: Double,
        val anchor: Double,
        val hits: Int,
    )

    private val edges = HashMap<Long, Int>()
    private val fail: IntArray
    private val depth: IntArray
    private val score: DoubleArray
    private val isEnd: BooleanArray
    private val childTokens: Array<IntArray>

    val rootTokens: IntArray get() = childTokens[0]
    val nodeCount: Int get() = isEnd.size

    init {
        val depthList = ArrayList<Int>().apply { add(0) }
        val isEndList = ArrayList<Boolean>().apply { add(false) }
        val childList = ArrayList<MutableList<Int>>().apply { add(ArrayList()) }

        for (sequence in sequences) {
            if (sequence.isEmpty()) continue
            var node = 0
            for (token in sequence) {
                val key = edgeKey(node, token)
                val existing = edges[key]
                if (existing != null) {
                    node = existing
                } else {
                    val next = isEndList.size
                    edges[key] = next
                    depthList.add(depthList[node] + 1)
                    isEndList.add(false)
                    childList.add(ArrayList())
                    childList[node].add(token)
                    node = next
                }
            }
            isEndList[node] = true
        }

        childTokens = Array(childList.size) { i -> childList[i].sorted().toIntArray() }

        val failArr = IntArray(isEndList.size)
        val queue = ArrayDeque<Int>()
        for (t in childTokens[0]) {
            queue.add(edges[edgeKey(0, t)]!!)
        }
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (token in childTokens[parent]) {
                val child = edges[edgeKey(parent, token)]!!
                var candidate = failArr[parent]
                while (candidate != 0 && !edges.containsKey(edgeKey(candidate, token))) {
                    candidate = failArr[candidate]
                }
                failArr[child] = edges[edgeKey(candidate, token)] ?: 0
                queue.add(child)
            }
        }

        fail = failArr
        depth = depthList.toIntArray()
        isEnd = isEndList.toBooleanArray()
        score = DoubleArray(depth.size) { i -> perTokenBias * min(depth[i], maxScoredDepth) }
    }

    fun childrenOf(state: State): IntArray = childTokens[state.node]

    fun bias(state: State): Double = state.committed + score[state.node] - state.anchor

    fun step(
        state: State,
        token: Int,
    ): State {
        var anchor = state.anchor
        val node =
            edges[edgeKey(state.node, token)] ?: run {
                var candidate = state.node
                var found = 0
                while (candidate != 0) {
                    candidate = fail[candidate]
                    val target = edges[edgeKey(candidate, token)]
                    if (target != null) {
                        found = target
                        break
                    }
                }
                anchor = 0.0
                found
            }
        var committed = state.committed
        var hits = state.hits
        if (isEnd[node]) {
            val reached = score[node]
            committed += reached - anchor
            anchor = reached
            hits++
        }
        return State(node, committed, anchor, hits)
    }

    /**
     * Walks [tokens] linearly and returns a boolean mask marking positions belonging to any
     * matched hotword span so [AcousticHintExtractor] does not challenge them (HINT-1).
     */
    fun protectedMask(tokens: IntArray): BooleanArray {
        val mask = BooleanArray(tokens.size)
        var state = ROOT
        for (i in tokens.indices) {
            state = step(state, tokens[i])
            if (isEnd[state.node]) {
                val d = depth[state.node]
                val start = max(0, i - d + 1)
                for (pos in start..i) {
                    mask[pos] = true
                }
            }
        }
        return mask
    }

    companion object {
        val ROOT = State(0, 0.0, 0.0, 0)

        private fun edgeKey(
            node: Int,
            token: Int,
        ): Long = (node.toLong() shl 32) or (token.toLong() and 0xFFFFFFFFL)
    }
}
