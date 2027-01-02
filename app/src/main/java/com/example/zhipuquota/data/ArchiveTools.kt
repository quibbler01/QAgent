package com.example.zhipuquota.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.example.zhipuquota.data.messages.ToolDef
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 归档域工具：工作区打包/解包（java.util.zip 内置实现，零依赖）。 */

/** 打包工作区文件/目录为 zip（多路径用逗号分隔；目录递归包含）。 */
class ZipPackTool(
    private val maxBytes: Long = 100L * 1024 * 1024
) : WorkspaceTool {
    override val def = ToolDef(
        "zip_pack",
        "把工作区内多个文件/目录打包为一个 zip（逗号分隔路径，目录递归）",
        schema(
            "paths" to "要打包的路径，逗号分隔（如 notes.md,images/,src）",
            "out" to "输出 zip 的工作区内路径（如 backup.zip）"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val pathsEl = input["paths"]?.jsonPrimitive?.content ?: return ToolResult.err("缺少 paths")
        val outEl = input["out"]?.jsonPrimitive?.content ?: return ToolResult.err("缺少 out")
        val out = File(outEl)   // 已沙箱化
        val items = pathsEl.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
        if (items.isEmpty()) return ToolResult.err("paths 为空")
        if (out.exists() && out.length() > 0) return ToolResult.err("目标已存在（不覆盖）: $outEl")

        val collected = LinkedHashMap<File, String>()   // file → zip 内相对路径
        for (p in items) {
            val f = File(p)
            if (!f.exists()) return ToolResult.err("路径不存在: $p")
            val baseName = f.name
            if (f.isFile) {
                collected[f] = baseName
            } else {
                f.walkTopDown().filter { it.isFile }.forEach {
                    collected[it] = baseName + "/" + it.relativeTo(f).invariantSeparatorsPath
                }
            }
        }
        if (collected.isEmpty()) return ToolResult.err("没有可打包的文件")
        out.parentFile?.mkdirs()
        var total = 0L
        try {
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                for ((f, entryName) in collected) {
                    zip.putNextEntry(ZipEntry(entryName))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    total += f.length()
                    if (out.length() > maxBytes) {
                        zip.close(); out.delete()
                        return ToolResult.err("打包超过 ${maxBytes / 1024 / 1024}MB 上限，已中止清理")
                    }
                }
            }
        } catch (e: Exception) {
            out.delete()
            return ToolResult.err("打包失败: ${e.message}")
        }
        return ToolResult.ok("已打包 ${collected.size} 个文件（源合计 $total 字节）→ ${out.path}（${out.length()} 字节）")
    }
}

/** 解压 zip 到工作区目录（zip-slip 防护：条目路径越出目标目录即拒绝）。 */
class ZipUnpackTool : WorkspaceTool {
    override val def = ToolDef(
        "zip_unpack", "解压工作区 zip 到指定目录（自动防路径穿越）",
        schema(
            "zip" to "zip 文件的工作区内路径",
            "dest" to "解压目标目录（如 unpacked/），不存在自动创建"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val zipEl = input["zip"]?.jsonPrimitive?.content ?: return ToolResult.err("缺少 zip")
        val destEl = input["dest"]?.jsonPrimitive?.content ?: return ToolResult.err("缺少 dest")
        val zip = File(zipEl)
        if (!zip.isFile) return ToolResult.err("zip 文件不存在: $zipEl")
        val dest = File(destEl)
        val destCanonical = dest.canonicalFile.apply { mkdirs() }

        var count = 0
        var total = 0L
        try {
            ZipInputStream(zip.inputStream().buffered()).use { zin ->
                while (true) {
                    val entry = zin.nextEntry ?: break
                    if (entry.isDirectory) { zin.closeEntry(); continue }
                    // zip-slip 防护：条目名归一后必须在目标目录内
                    val outFile = File(dest, entry.name)
                    if (!outFile.canonicalFile.path.startsWith(destCanonical.path)) {
                        zin.closeEntry()
                        return ToolResult.err("zip 内含非法路径条目（zip-slip）: ${entry.name}，已中止")
                    }
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { zin.copyTo(it) }
                    total += outFile.length()
                    count++
                    zin.closeEntry()
                }
            }
        } catch (e: Exception) {
            return ToolResult.err("解压失败（可能不是合法 zip）: ${e.message}")
        }
        if (count == 0) return ToolResult.err("zip 内没有文件")
        return ToolResult.ok("已解压 $count 个文件（合计 $total 字节）→ ${dest.path}")
    }
}
