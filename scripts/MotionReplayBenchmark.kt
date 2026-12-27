// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion.replay

import dev.rotateyes.core.model.SensitivityProfile
import java.io.File
import java.lang.management.ManagementFactory

fun main(args: Array<String>) {
    val runs = SensitivityProfile.entries.flatMap { listOf(Replay(it, false), Replay(it, true)) }
    val expected = File(args.single()).bufferedWriter().use { out -> runs.sumOf { it.run(out) } }
    val clock = ManagementFactory.getThreadMXBean()
    check(clock.isCurrentThreadCpuTimeSupported)
    if (!clock.isThreadCpuTimeEnabled) clock.isThreadCpuTimeEnabled = true
    fun sweep() = check(runs.sumOf { it.run() } == expected)
    repeat(16) { sweep() }
    // CPU time of the replay thread only. Excludes input generation, trace I/O and Android hardware.
    val ns = LongArray(11) {
        val start = clock.currentThreadCpuTime
        repeat(4) { sweep() }
        clock.currentThreadCpuTime - start
    }
    println("CPU ns/sample " + ns.sorted()[ns.size / 2].toDouble() / (4 * 16 * 256 * runs.size))
}
