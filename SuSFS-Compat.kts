#!/usr/bin/env kotlin
// SuSFS compatibility patcher
//
// Usage: kotlin SuSFS-Compat.kts <apply|postfix|revert> [workDir] [--dry-run]
// Env:   KERNELMODULE (e.g. android15-6.6), SUBLEVEL (e.g. 30)
//
// Design notes
//  * Every edit happens in memory. Files are written only at the very end,
//    so a failure never leaves the tree half-patched.
//  * Files are read/written as ISO-8859-1, so every byte round-trips exactly.
//  * Edits are scoped (per function / per block) and idempotent.
//  * Rules are data: one table drives both apply and revert.

import java.io.File
import kotlin.system.exitProcess

// ====================================================
// Configuration
// ====================================================
val positional = args.filter { !it.startsWith("--") }
val dryRun = "--dry-run" in args
val mode = positional.getOrNull(0)?.lowercase() ?: "apply"
val workDir = positional.getOrNull(1) ?: "kernel_workspace/kernel_platform/common"
val kernelModule: String = System.getenv("KERNELMODULE").orEmpty().trim()
val sublevelEnv: String? = System.getenv("SUBLEVEL")?.trim()?.takeIf { it.isNotEmpty() }

class PatchException(message: String) : Exception(message)

val sublevel: Int =
    if (sublevelEnv == null) {
        println("[Warn]    SUBLEVEL not set, assuming 0 (every '<= N' rule will match)")
        0
    } else {
        sublevelEnv.toIntOrNull()
            ?: throw PatchException("SUBLEVEL is not an integer: '$sublevelEnv'")
    }

// ====================================================
// Logging
// ====================================================
fun log(tag: String, rel: String, detail: String) =
    println("[$tag]".padEnd(10) + "$rel | $detail")

// ====================================================
// In-memory source files
// ====================================================
class Src(root: File, val rel: String) {
    private val file = File(root, rel)
    private val original: String =
        if (file.isFile) file.readText(Charsets.ISO_8859_1)
        else throw PatchException("Required file does not exist: $rel")

    var text: String = original
    val dirty: Boolean get() = text != original

    fun save() = file.writeText(text, Charsets.ISO_8859_1)
    fun contains(s: String) = text.contains(s)

    /** Edit as a list of lines. Returns true only if the content really changed. */
    fun lineEdit(block: MutableList<String>.() -> Unit): Boolean {
        val lines = text.split("\n").toMutableList()
        lines.block()
        val updated = lines.joinToString("\n")
        if (updated == text) return false
        text = updated
        return true
    }

    fun replaceRegex(re: Regex, replacement: String): Boolean {
        val updated = re.replace(text) { replacement } // literal replacement, no $ groups
        if (updated == text) return false
        text = updated
        return true
    }

    fun replaceLiteral(old: String, new: String): Boolean {
        val updated = text.replace(old, new)
        if (updated == text) return false
        text = updated
        return true
    }
}

val sources = LinkedHashMap<String, Src>()
val pendingDeletes = mutableListOf<File>()

fun src(rel: String): Src = sources.getOrPut(rel) { Src(File(workDir), rel) }
fun srcOrNull(rel: String): Src? =
    if (File(workDir, rel).isFile) src(rel) else null

fun commit() {
    val dirty = sources.values.filter { it.dirty }
    if (!dryRun) {
        dirty.forEach { it.save() }
        pendingDeletes.forEach { if (it.exists()) it.delete() }
    }
    println(
        (if (dryRun) "Dry run: would write " else "Wrote ") + "${dirty.size} file(s)"
    )
}

/** Run one edit and log Apply/PostFix/Revert only when something actually changed. */
fun Src.step(tag: String, detail: String, op: Src.() -> Boolean) {
    if (op()) log(tag, rel, detail) else log("Skip", rel, "$detail (nothing to do)")
}

// ====================================================
// Line helpers
// ====================================================
fun String.indent() = takeWhile { it == ' ' || it == '\t' }

/** True if [block] already appears as consecutive lines (whitespace-insensitive). */
fun List<String>.containsBlock(block: List<String>): Boolean {
    val b = block.map { it.trim() }
    if (b.isEmpty()) return true
    if (size < b.size) return false
    return (0..size - b.size).any { i -> b.indices.all { this[i + it].trim() == b[it] } }
}

/** Range from the signature line to the first column-0 closing brace. */
fun List<String>.functionRange(signature: Regex): IntRange? {
    val start = indexOfFirst { signature.containsMatchIn(it) }
    if (start < 0) return null
    val end = (start + 1 until size).firstOrNull { this[it] == "}" } ?: return null
    return start..end
}

/**
 * Insert lines after (or before) the first line matching one of [anchors]
 * (tried in order). New lines inherit the anchor's indentation.
 * Idempotent: does nothing when the block is already present.
 */
fun Src.insert(
    anchors: List<Regex>,
    newLines: List<String>,
    before: Boolean = false,
    matchIndent: Boolean = true
): Boolean = lineEdit {
    if (containsBlock(newLines)) return@lineEdit
    var idx = -1
    for (a in anchors) {
        idx = indexOfFirst { a.containsMatchIn(it) }
        if (idx >= 0) break
    }
    if (idx < 0) {
        throw PatchException(
            "Anchor not found in $rel: ${anchors.joinToString(" | ") { it.pattern }}"
        )
    }
    val pad = if (matchIndent) this[idx].indent() else ""
    addAll(
        if (before) idx else idx + 1,
        newLines.map { if (it.isEmpty()) it else pad + it }
    )
}

fun Src.insertAfterLastInclude(newLines: List<String>): Boolean = lineEdit {
    if (containsBlock(newLines)) return@lineEdit
    val last = indexOfLast { it.trimStart().startsWith("#include") }
    addAll(if (last >= 0) last + 1 else 0, newLines)
}

fun Src.deleteLines(re: Regex): Boolean = lineEdit { removeAll { re.containsMatchIn(it) } }

// ====================================================
// Include helpers
// ====================================================
fun includeRe(header: String) = Regex("""^#include <${Regex.escape(header)}>\s*$""")

fun addInclude(
    path: String,
    header: String,
    after: String? = null,
    tag: String = "Apply",
    fallbackFirst: Boolean = false
) {
    val anchors = buildList {
        if (after != null) add(includeRe(after))
        if (after == null || fallbackFirst) add(Regex("""^#include """))
    }
    val verb = if (tag == "Revert") "Restored" else "Added"
    src(path).step(tag, "$verb <$header> include") {
        insert(anchors, listOf("#include <$header>"))
    }
}

fun removeInclude(path: String, header: String, tag: String = "Apply") {
    src(path).step(tag, "Removed <$header> include") { deleteLines(includeRe(header)) }
}

// ====================================================
// Inotify fdinfo
// ====================================================
val inotifyFnRe =
    Regex("""^static void inotify_fdinfo\(struct seq_file \*m, struct fsnotify_mark \*mark\)$""")
val maskArgRe = Regex("""\bmask,\s*mark(?:\.|->)ignored_mask""") // accepts '.' and '->'
const val MASK_DECL = "u32 mask = mark->mask & IN_ALL_EVENTS;"
val maskHelper = listOf(
    "static inline u32 inotify_mark_user_mask(struct fsnotify_mark *mark)",
    "{",
    "\treturn mark->mask & IN_ALL_EVENTS;",
    "}",
    ""
)
val maskComment = listOf(
    "/*",
    " * IN_ALL_EVENTS represents all of the mask bits",
    " * that we expose to userspace.  There is at",
    " * least one bit (FS_EVENT_ON_CHILD) which is",
    " * used only internally to the kernel.",
    " */"
)

// All edits are limited to inotify_fdinfo(), so fanotify's identical
// "ignored_mask:%x" format string is left alone.
fun applyFdinfo() {
    val s = src("fs/notify/fdinfo.c")
    if (s.contains("inotify_mark_user_mask(")) {
        log("Skip", s.rel, "fdinfo patch already applied")
        return
    }
    s.step("Apply", "Adapted inotify_fdinfo() to the SuSFS mask output") {
        lineEdit {
            val fn = functionRange(inotifyFnRe)
                ?: throw PatchException("inotify_fdinfo() not found in $rel")

            var replaced = 0
            for (i in fn) {
                val before = this[i]
                val after = maskArgRe
                    .replace(before) { "inotify_mark_user_mask(mark)" }
                    .replace("ignored_mask:%x", "ignored_mask:0")
                if (after != before) this[i] = after
                if (after.contains("inotify_mark_user_mask(mark)")) replaced++
            }
            if (replaced == 0) {
                throw PatchException("Expected 'mask, mark->ignored_mask' not found in inotify_fdinfo() ($rel)")
            }

            // Remove the inline comment + 'u32 mask = ...' (now unused)
            val decl = fn.firstOrNull { this[it].trim() == MASK_DECL }
            if (decl != null) {
                var from = decl
                var j = decl - 1
                while (j > fn.first) {
                    val t = this[j].trim()
                    if (t == "/*") { from = j; break }
                    if (!t.startsWith("*")) break
                    j--
                }
                subList(from, decl + 1).clear()
            } else {
                println("[Warn]    $rel | '$MASK_DECL' not found; leaving surrounding code alone")
            }

            addAll(fn.first, maskHelper) // helper goes right before the function
        }
    }
}

fun revertFdinfo() {
    val s = srcOrNull("fs/notify/fdinfo.c")
        ?: return log("Skip", "fs/notify/fdinfo.c", "file does not exist")
    s.step("Revert", "Restored original inotify_fdinfo() mask handling") {
        if (!contains("inotify_mark_user_mask(") && !contains("ignored_mask:0")) return@step false
        lineEdit {
            val fn = functionRange(inotifyFnRe)
                ?: throw PatchException("inotify_fdinfo() not found in $rel")

            for (i in fn) {
                this[i] = this[i]
                    .replace("inotify_mark_user_mask(mark)", "mask, mark->ignored_mask")
                    .replace("ignored_mask:0", "ignored_mask:%x")
            }

            // Put the comment + mask declaration back
            if (fn.none { this[it].trim() == MASK_DECL }) {
                val ifIdx = fn.firstOrNull { this[it].trim() == "if (inode) {" }
                if (ifIdx != null) {
                    val pad = this[ifIdx].indent() + "\t"
                    addAll(ifIdx + 1, (maskComment + MASK_DECL).map { pad + it })
                } else {
                    println("[Warn]    $rel | 'if (inode) {' not found; mask declaration not restored")
                }
            }

            // Remove the helper (search again, indexes moved)
            val h = indexOfFirst { it.trim() == maskHelper[0] }
            if (h >= 0) {
                val e = (h until size).firstOrNull { this[it] == "}" }
                    ?: throw PatchException("Unterminated inotify_mark_user_mask() in $rel")
                val end = if (e + 1 < size && this[e + 1].isEmpty()) e + 1 else e
                subList(h, end + 1).clear()
            }
        }
    }
}

// ====================================================
// Android 12 / 5.10: this_len type
// ====================================================
val thisLenRe =
    Regex("""\b(int|size_t)\s+this_len\s*=\s*min_t\s*\(\s*\1\s*,""")

fun applyThisLen() = src("fs/proc/base.c").step("Apply", "Normalized this_len / min_t() to size_t") {
    replaceRegex(thisLenRe, "size_t this_len = min_t(size_t,")
}

fun revertThisLen() = src("fs/proc/base.c").step("Revert", "Restored int this_len / min_t(int)") {
    replaceRegex(thisLenRe, "int this_len = min_t(int,")
}

// ====================================================
// Android 13 / 5.15: mnt_idmapping includes
// ====================================================
fun applyIdmapIncludes() {
    addInclude("fs/namespace.c", "linux/mnt_idmapping.h", after = "linux/shmem_fs.h")
    addInclude("fs/open.c", "linux/mnt_idmapping.h", after = "linux/compat.h")
}

fun revertIdmapIncludes() {
    removeInclude("fs/namespace.c", "linux/mnt_idmapping.h", "Revert")
    removeInclude("fs/open.c", "linux/mnt_idmapping.h", "Revert")
    srcOrNull("fs/susfs.c")?.step("Revert", "Restored SuSFS i_uid_into_mnt() form") {
        val a = replaceLiteral(
            "i_uid_into_mnt(i_user_ns(&fi->inode), &fi->inode).val",
            "i_uid_into_mnt(&init_user_ns, &fi->inode).val"
        )
        val b = replaceLiteral(
            "i_uid_into_mnt(i_user_ns(inode), inode).val",
            "i_uid_into_mnt(&init_user_ns, inode).val"
        )
        a || b
    }
}

// ====================================================
// Android 15 / 6.6: VMA block (task_mmu.c)
// ====================================================
val vmaCallRe = Regex("""smap_gather_stats\(vma, &mss, last_vma_end\);""")
val vmaIfRe = Regex("""^\s*if\s*\(vma->vm_end > last_vma_end\)\s*(\{?)\s*$""")
const val VMA_ASSIGN = "last_vma_end = vma->vm_end;"
const val NR_SUBPAGES = "unsigned int nr_subpages = __PAGE_SIZE / PAGE_SIZE;"
const val PAGEMAP_RES = "pagemap_entry_t *res = NULL;"

fun applyAndroid15Vma() {
    val s = src("fs/proc/task_mmu.c")

    s.step("Apply", "Wrapped last_vma_end update in a conditional block") {
        lineEdit {
            val call = indexOfFirst { vmaCallRe.containsMatchIn(it) }
            if (call < 1) throw PatchException("smap_gather_stats(.., last_vma_end) call not found in $rel")
            if (getOrNull(call + 1)?.trim() == VMA_ASSIGN) return@lineEdit // already applied
            val m = vmaIfRe.find(this[call - 1])
                ?: throw PatchException("'if (vma->vm_end > last_vma_end)' not found before the call in $rel")
            if (m.groupValues[1].isNotEmpty()) return@lineEdit // already braced

            val ifIndent = this[call - 1].indent()
            val callIndent = this[call].indent()
            this[call - 1] = this[call - 1].trimEnd() + " {"
            add(call + 1, callIndent + VMA_ASSIGN)
            add(call + 2, "$ifIndent}")
        }
    }

    s.step("Apply", "Added nr_subpages and pagemap_entry_t declarations") {
        if (text.contains("unsigned int nr_subpages")) return@step false
        insert(listOf(Regex("""int ret = 0, copied = 0;""")), listOf(NR_SUBPAGES, PAGEMAP_RES))
    }
}

fun revertAndroid15Vma() {
    val s = srcOrNull("fs/proc/task_mmu.c")
        ?: return log("Skip", "fs/proc/task_mmu.c", "file does not exist")

    s.step("Revert", "Removed nr_subpages / pagemap_entry_t declarations") {
        lineEdit { removeAll { it.trim() == NR_SUBPAGES || it.trim() == PAGEMAP_RES } }
    }

    // Only touch the exact block the patch created:  if (...) {  call;  assign;  }
    s.step("Revert", "Restored original unbraced VMA end check") {
        lineEdit {
            val call = indexOfFirst { vmaCallRe.containsMatchIn(it) }
            if (call < 1) return@lineEdit
            val braced = vmaIfRe.find(this[call - 1])?.groupValues?.get(1)?.isNotEmpty() == true
            if (braced &&
                getOrNull(call + 1)?.trim() == VMA_ASSIGN &&
                getOrNull(call + 2)?.trim() == "}"
            ) {
                removeAt(call + 2)
                removeAt(call + 1)
                this[call - 1] = this[call - 1].trimEnd().removeSuffix("{").trimEnd()
            }
        }
    }
}

// ====================================================
// Android 16 / 6.12: SUS_MAP fallback port (task_mmu.c)
// ====================================================
fun fixSusMapTaskMmu() {
    val s = srcOrNull("fs/proc/task_mmu.c")
        ?: return log("Skip", "fs/proc/task_mmu.c", "file does not exist")
    val marker = "SUSFS_IS_INODE_SUS_MAP"
    var content = s.text
    var changed = false
    var allGuarded = true

    fun range(signature: String): IntRange? {
        val start = content.indexOf(signature)
        if (start < 0) return null
        val end = content.indexOf("\n}\n", start)
        if (end < 0) return null
        return start until end + 3
    }

    // --- show_smap(): hide SUS_MAP VMAs ---
    val smapRange = range("static int show_smap(struct seq_file *m, void *v)")
    if (smapRange == null) {
        allGuarded = false
    } else {
        val body = content.substring(smapRange)
        if (!body.contains(marker)) {
            val anchor = Regex(
                """(?m)^[ \t]*(if \(!vma_(data_)?pages\(vma\)\)|smap_gather_stats\()"""
            )
            val match = anchor.find(body)
                ?: throw PatchException("show_smap(): insertion anchor not found")
            val block =
                "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                "\tif (vma->vm_file) {\n" +
                "\t\tif (SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file)))\n" +
                "\t\t\treturn 0;\n" +
                "\t}\n" +
                "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n\n"
            val updated = body.substring(0, match.range.first) + block +
                body.substring(match.range.first)
            content = content.replaceRange(smapRange, updated)
            changed = true
            log("PostFix", s.rel, "Inserted SUS_MAP check at the top of show_smap()")
        }
    }

    // --- show_smaps_rollup(): old and refactored layouts ---
    val rollupRange = range("static int show_smaps_rollup(struct seq_file *m, void *v)")
    if (rollupRange == null) {
        allGuarded = false
    } else {
        val body = content.substring(rollupRange)
        if (!body.contains(marker)) {
            val oldCall = Regex(
                """(?m)^([ \t]+)smap_gather_stats\(vma, &mss, (0|last_vma_end)\);$"""
            )
            val updated: String
            if (oldCall.containsMatchIn(body)) {
                updated = oldCall.replace(body) { m ->
                    val indent = m.groupValues[1]
                    val offset = m.groupValues[2]
                    "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                    "${indent}if (!vma->vm_file || !(SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file))))\n" +
                    "#endif\n" +
                    "${indent}\tsmap_gather_stats(vma, &mss, $offset);"
                }
                log("PostFix", s.rel, "Guarded show_smaps_rollup() stats call (pre-refactor layout)")
            } else {
                val ifMatch = Regex("""(?m)^([ \t]*)if \(vma->vm_start < last_vma_end\)""").find(body)
                val endMatch = Regex("""(?m)^[ \t]*last_vma_end = vma->vm_end;$""").find(body)
                if (ifMatch == null || endMatch == null ||
                    endMatch.range.first < ifMatch.range.first
                ) {
                    throw PatchException("show_smaps_rollup(): refactored insertion anchors not found")
                }
                val indent = ifMatch.groupValues[1]
                val beforeBlock =
                    "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                    "${indent}if (vma->vm_file && SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file)))\n" +
                    "${indent}\tgoto bypass_orig_flow;\n" +
                    "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n\n"
                val afterBlock =
                    "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                    "bypass_orig_flow:\n" +
                    "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n"
                updated = body.substring(0, ifMatch.range.first) + beforeBlock +
                    body.substring(ifMatch.range.first, endMatch.range.first) +
                    afterBlock + body.substring(endMatch.range.first)
                log("PostFix", s.rel, "Inserted SUS_MAP bypass flow in show_smaps_rollup() (refactored layout)")
            }
            content = content.replaceRange(rollupRange, updated)
            changed = true
        }
    }

    if (!changed) {
        log("Skip", s.rel, "SUS_MAP fallback already applied or functions not found")
        return
    }
    s.text = content

    // Drop the stale .rej only when both functions are now guarded.
    val rej = File(workDir, "fs/proc/task_mmu.c.rej")
    if (allGuarded && rej.exists()) {
        pendingDeletes += rej
        log("PostFix", "fs/proc/task_mmu.c.rej", "Will remove stale reject file after manual SUS_MAP port")
    }
}

// ====================================================
// Post-patch fixups (PostFix mode)
// ====================================================
fun fixVmaPadStart(s: Src) = s.step("PostFix", "Inserted VMA_PAD_START() fallback") {
    val provided =
        Regex("""#include <linux/pgsize_migration(_inline)?\.h>""").containsMatchIn(text) ||
        Regex("""(?m)^\s*#define\s+VMA_PAD_START\b""").containsMatchIn(text)
    if (!contains("VMA_PAD_START(") || provided) false
    else insertAfterLastInclude(
        listOf("#ifndef VMA_PAD_START", "#define VMA_PAD_START(vma) ((vma)->vm_end)", "#endif")
    )
}

fun fixFoldFilemap(s: Src) = s.step("PostFix", "Fixed __fold_filemap_fixup_entry() compatibility") {
    val defined = Regex("""(?m)static\s+inline\s+void\s+__fold_filemap_fixup_entry""")
    if (!contains("__fold_filemap_fixup_entry(") || defined.containsMatchIn(text)) return@step false

    val header = File(workDir, "include/linux/page_size_compat.h")
    val headerHasFn = header.isFile &&
        header.readText(Charsets.ISO_8859_1).contains("__fold_filemap_fixup_entry")

    if (headerHasFn) {
        insertAfterLastInclude(listOf("#include <linux/page_size_compat.h>"))
    } else {
        insertAfterLastInclude(
            listOf(
                "static inline void __fold_filemap_fixup_entry(struct vma_iterator *iter, unsigned long *end) { }"
            )
        )
    }
}

fun postfix() {
    srcOrNull("fs/proc/task_mmu.c")?.let {
        fixVmaPadStart(it)
        fixFoldFilemap(it)
    }

    if (kernelModule == "android12-5.10" || kernelModule == "android13-5.10") {
        srcOrNull("fs/namei.c")?.step("PostFix", "Rewrote 4-arg set_nameidata() to 3-arg form") {
            replaceLiteral(
                "set_nameidata(nd, old_dfd, fake_filename, NULL)",
                "set_nameidata(nd, old_dfd, fake_filename)"
            )
        }
    }

    if (kernelModule == "android16-6.12") {
        srcOrNull("fs/open.c")?.step("PostFix", "Rewrote 3-arg getname_flags() to 2-arg form") {
            replaceLiteral(
                "getname_flags(filename, lookup_flags, NULL)",
                "getname_flags(filename, lookup_flags)"
            )
        }
        fixSusMapTaskMmu()
    }
}

// ====================================================
// Rule table (drives Apply and Revert)
// ====================================================
class Rule(
    val module: String,
    val sublevels: IntRange,
    val apply: () -> Unit,
    val revert: () -> Unit
)

val ANY = Int.MAX_VALUE

val rules = listOf(
    // Android 12 / 5.10
    Rule("android12-5.10", 0..43, { applyThisLen() }, { revertThisLen() }),
    Rule("android12-5.10", 0..117, { applyFdinfo() }, { revertFdinfo() }),

    // Android 13 / 5.10
    Rule("android13-5.10", 0..107, { applyFdinfo() }, { revertFdinfo() }),

    // Android 13 / 5.15
    Rule("android13-5.15", 0..41, { applyIdmapIncludes() }, { revertIdmapIncludes() }),
    Rule("android13-5.15", 0..41, { applyFdinfo() }, { revertFdinfo() }),
    Rule(
        "android13-5.15", 123..ANY,
        { removeInclude("mm/memory.c", "linux/swap_slots.h") },
        {
            src("mm/memory.c").step("Revert", "Restored <linux/swap_slots.h> include") {
                insert(
                    listOf(Regex("""#ifdef CONFIG_KSU_SUSFS_SUS_MAP""")),
                    listOf("#include <linux/swap_slots.h>"),
                    before = true
                )
            }
        }
    ),

    // Android 14 / 6.1
    Rule(
        "android14-6.1", 0..25,
        { addInclude("fs/proc/base.c", "trace/hooks/sched.h", after = "trace/events/oom.h") },
        { removeInclude("fs/proc/base.c", "trace/hooks/sched.h", "Revert") }
    ),
    Rule(
        "android14-6.1", 0..141,
        { addInclude("fs/proc/base.c", "linux/dma-buf.h", after = "linux/cpufreq_times.h") },
        { removeInclude("fs/proc/base.c", "linux/dma-buf.h", "Revert") }
    ),

    // Android 15 / 6.6
    Rule("android15-6.6", 0..30, { applyAndroid15Vma() }, { revertAndroid15Vma() }),
    Rule(
        "android15-6.6", 0..57,
        { addInclude("mm/memory.c", "linux/zswap.h", after = "linux/sched/sysctl.h") },
        { removeInclude("mm/memory.c", "linux/zswap.h", "Revert") }
    ),
    Rule(
        "android15-6.6", 0..92,
        { addInclude("fs/proc/base.c", "linux/dma-buf.h", after = "linux/cpufreq_times.h") },
        { removeInclude("fs/proc/base.c", "linux/dma-buf.h", "Revert") }
    ),

    // Android 16 / 6.12
    Rule(
        "android16-6.12", 0..38,
        { addInclude("fs/exec.c", "linux/dma-buf.h", after = "linux/ksm.h") },
        { removeInclude("fs/exec.c", "linux/dma-buf.h", "Revert") }
    ),
    Rule(
        "android16-6.12", 58..ANY,
        { removeInclude("fs/exec.c", "linux/dma-buf.h") },
        {
            addInclude(
                "fs/exec.c", "linux/dma-buf.h",
                after = "linux/ksm.h", tag = "Revert", fallbackFirst = true
            )
        }
    ),
    Rule(
        "android16-6.12", 69..ANY,
        {
            src("fs/proc/task_mmu.c").step("Apply", "Renamed vma_data_pages to vma_pages") {
                replaceRegex(Regex("""\bvma_data_pages\b"""), "vma_pages")
            }
        },
        {
            // NOTE: cannot tell patch-added uses from native ones, so this reverts all of them.
            println("[Warn]    fs/proc/task_mmu.c | revert renames EVERY vma_pages to vma_data_pages")
            src("fs/proc/task_mmu.c").step("Revert", "Restored vma_data_pages") {
                replaceRegex(Regex("""\bvma_pages\b"""), "vma_data_pages")
            }
        }
    )
)

val knownModules: Set<String> = rules.map { it.module }.toSet() + "android16-6.12"

fun activeRules() = rules.filter { it.module == kernelModule && sublevel in it.sublevels }

// ====================================================
// Execution
// ====================================================
try {
    if (kernelModule.isEmpty() || kernelModule !in knownModules) {
        println("[Warn]    No rules for KERNELMODULE='$kernelModule' (known: ${knownModules.sorted().joinToString()})")
    }
    when (mode) {
        "apply" -> activeRules().forEach { it.apply() }
        "postfix" -> postfix()
        "revert" -> activeRules().asReversed().forEach { it.revert() }
        else -> {
            println("Usage: kotlin SuSFS-Compat.kts <apply|postfix|revert> [workDir] [--dry-run]")
            exitProcess(1)
        }
    }
    commit()
    println(
        "🚀 SuSFS compatibility: ${mode.replaceFirstChar { it.uppercase() }} completed " +
        "(kernel = $kernelModule, sublevel = $sublevel)"
    )
} catch (e: Exception) {
    System.err.println("⚠️ SuSFS compatibility failed: ${e.message} (no files were written)")
    exitProcess(1)
}
