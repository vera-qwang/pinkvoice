package com.vera.pinkvoice.audio

import org.junit.Test
import java.io.File

/**
 * 黄金向量的**生成器**（JVM 专属）。
 *
 * ## 为什么生成器是 JVM 专属
 *
 * 它要**写文件**（把期望值写回源码树），而 commonMain 里没有文件 IO。
 * 生成器是一次性的工具，跑在开发机上，不进 CI。
 *
 * ## 怎么用
 *
 * ```bash
 * ./gradlew :core:audio:testDebugUnitTest \
 *   -Dpinkvoice.regenerate.golden=true \
 *   --tests '*GoldenVectorGenerator*'
 * ```
 *
 * 生成完记得 `git diff` 看一眼 —— 数值变了说明算法动了，
 * 要想清楚是不是**故意的**。
 *
 * ## 为什么要「生成文件」而不是「每次都重算」
 *
 * 因为要测的是**两个平台算出来的数是否一致**。
 * 如果期望值是每次现算的，那就测不到「一致」了 ——
 * 只能测「同一份代码在同一个平台上自洽」，那当然成立，没意义。
 *
 * 期望值必须**固定下来**，两个平台各自重算，然后互相对。
 */
class GoldenVectorGenerator {

    @Test
    fun regenerateGoldenVectors() {
        if (System.getProperty("pinkvoice.regenerate.golden") != "true") {
            println("[golden] 没设 pinkvoice.regenerate.golden=true —— 跳过生成")
            return
        }

        val values = GoldenVectorCases.compute()
        val sb = StringBuilder()
        sb.appendLine("package com.vera.pinkvoice.audio")
        sb.appendLine()
        sb.appendLine("/**")
        sb.appendLine(" * 黄金向量的期望值 —— **自动生成，不要手改**。")
        sb.appendLine(" *")
        sb.appendLine(" * 生成器：`core/audio/src/androidUnitTest/.../GoldenVectorGenerator.kt`")
        sb.appendLine(" * 用法见那个文件的注释。")
        sb.appendLine(" *")
        sb.appendLine(" * 这些值是 **JVM** 上算出来的；iOS 侧跑 `GoldenVectorTest` 时")
        sb.appendLine(" * 会重算一遍并与它们比对（容差见 `GoldenVectorCases.toleranceFor`）。")
        sb.appendLine(" */")
        sb.appendLine("object GoldenVectorData {")
        sb.appendLine()
        sb.appendLine("    /** 用例名 -> 期望值（按顺序）。 */")
        sb.appendLine("    val values: Map<String, DoubleArray> = mapOf(")
        for ((name, arr) in values) {
            sb.appendLine("        // ${GoldenVectorCases.describe(name)}")
            sb.appendLine("        \"$name\" to doubleArrayOf(")
            for (v in arr) {
                sb.appendLine("            ${GoldenVectorCases.literal(v)},")
            }
            sb.appendLine("        ),")
        }
        sb.appendLine("    )")
        sb.appendLine("}")

        // 写到源码树里（相对本模块的目录）
        val dir = File("src/commonTest/kotlin/com/vera/pinkvoice/audio")
        val out = File(dir, "GoldenVectorData.kt")
        check(dir.exists()) { "找不到目标目录：${dir.absolutePath}（本任务必须在 :core:audio 下运行）" }
        out.writeText(sb.toString(), Charsets.UTF_8)
        println("[golden] 已写入 ${out.absolutePath}")
        for ((name, arr) in values) {
            println("[golden]   $name = ${GoldenVectorCases.format(arr)}")
        }
    }
}
