package com.skydive.fold.core.routing

import com.skydive.fold.core.perception.NodeRect
import com.skydive.fold.core.perception.ScreenSnapshot
import com.skydive.fold.core.perception.UiNode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pre-Tap Live Lock-On & Semantic Target Guard Engine (<12 ms zero-screenshot UI Tree verification):
 *
 * 1. Pre-Tap Live Lock-On (`resolveBeforeTouch`):
 *    - Right before touching the screen for a TapNode / LongPressNode / DoubleTapNode, re-locates
 *      the EXACT target element across the entire live screen!
 *    - If the target shifted (e.g. "Dafa" moved 350px downward during scroll), locks onto its LIVE
 *      pixel bounds automatically!
 *    - If a labeled target scrolled OFF-SCREEN completely, ABORTS the tap safely so Sky NEVER taps
 *      whoever else now occupies the stale coordinates!
 *
 * 2. Semantic Target Guard (`verifyAndGroundSemanticTarget`):
 *    - Prevents grid-column / stale-SoM mis-taps (e.g., tapping left-column `dd_module_product_card_3`
 *      "Stylo" when the user & AI's own reason clearly asked for "Ofero Magical 3 Pro" visible on
 *      the right column of the exact same screen!).
 *    - Uses discriminative (IDF-weighted) token scoring so shared category words ("sepeda listrik")
 *      never override unique entity/model tokens ("ofero", "magical", "3", "pro"), while safely
 *      excluding search boxes (`isEditable`) and never interfering with positional or generic button taps!
 */
object LiveTargetLockOn {

    sealed interface LockResult {
        data class Locked(val liveNode: UiNode, val shiftedPx: Int) : LockResult
        data class MovedOffScreen(val label: String) : LockResult
    }

    data class SemanticResolution(
        val resolvedNode: UiNode,
        val wasCorrected: Boolean = false,
        val correctionNote: String = ""
    )

    private val genericTapStopWords = setOf(
        // Indonesian verbs / generic UI terms / positional hints / icon actions
        "memilih", "pilih", "pilihkan", "ketuk", "mengetuk", "pencet", "memencet", "klik",
        "tekan", "menekan", "buka", "membuka", "tombol", "ikon", "icon", "elemen", "element",
        "kartu", "card", "produk", "barang", "item", "menu", "opsi", "tab", "halaman", "layar",
        "itu", "ini", "yang", "di", "ke", "dari", "pada", "untuk", "buat", "dengan", "dan",
        "atau", "sebelah", "kiri", "kanan", "atas", "bawah", "tengah", "pertama", "kedua",
        "ketiga", "keempat", "teratas", "terakhir", "paling", "nomor", "kembali", "tutup",
        "batal", "oke", "ok", "ya", "lanjut", "berikutnya", "selesai", "kirim", "bagikan",
        "profil", "beranda", "home", "cari", "pencarian", "kolom", "kotak", "input", "ketik",
        "tolong", "coba", "langsung", "sekarang", "aja", "saja", "dong", "nih",
        "keranjang", "cart", "suka", "like", "beli", "ikuti", "follow", "toko", "varian",
        "komentar", "comment", "share", "play", "pause", "putar", "jeda", "hapus", "edit",
        "setting", "pengaturan", "setelan", "notifikasi", "pesan", "chat", "silang", "close",
        "tambahkan", "tambah", "simpan", "bookmark", "unduh", "download", "filter", "urutkan",
        // Thai verbs / generic UI terms / positional hints / icon actions
        "เลือก", "กด", "แตะ", "คลิก", "กดปุ่ม", "แตะปุ่ม", "ปุ่ม", "ไอคอน", "ไอค่อน",
        "รายการ", "สินค้า", "ของ", "ชิ้น", "เมนู", "ตัวเลือก", "แท็บ", "หน้า", "หน้าจอ", "จอ",
        "นี้", "นั้น", "อันนั้น", "อันนี้", "ที่", "ใน", "บน", "ล่าง", "จาก", "ไป", "ยัง",
        "สำหรับ", "ให้", "กับ", "และ", "หรือ", "ข้าง", "ซ้าย", "ขวา", "กลาง", "แรก", "สอง",
        "สาม", "สี่", "บนสุด", "ล่างสุด", "สุดท้าย", "ที่สุด", "หมายเลข", "กลับ", "ปิด",
        "ยกเลิก", "ตกลง", "โอเค", "ใช่", "ต่อไป", "ถัดไป", "เสร็จ", "ส่ง", "แชร์",
        "โปรไฟล์", "หน้าแรก", "ค้นหา", "ค้น", "หา", "ช่อง", "ช่องค้นหา", "กล่อง", "พิมพ์",
        "เขียน", "กรุณา", "ช่วย", "ลอง", "เลย", "หน่อย", "ตอนนี้", "สิ", "ครับ", "ค่ะ", "นะ",
        "ตะกร้า", "ถูกใจ", "ชอบ", "ซื้อ", "ติดตาม", "ร้าน", "ร้านค้า", "ความคิดเห็น",
        "คอมเมนต์", "เล่น", "หยุด", "หยุดชั่วคราว", "ลบ", "แก้ไข", "ตั้งค่า", "การตั้งค่า",
        "แจ้งเตือน", "ข้อความ", "แชท", "กากบาท", "ปิดหน้า", "เพิ่ม", "เพิ่มเติม", "บันทึก",
        "บุ๊กมาร์ก", "ดาวน์โหลด", "ตัวกรอง", "กรอง", "เรียงลำดับ", "เรียง", "เปิด", "แสดง",
        "ดู", "ดูเพิ่มเติม",
        // English verbs / generic UI terms
        "tap", "tapping", "click", "clicking", "select", "selecting", "press", "pressing",
        "open", "opening", "button", "btn", "the", "this", "that", "for", "with", "from",
        "left", "right", "top", "bottom", "first", "second", "third", "back",
        "cancel", "next", "done", "send", "profile", "search", "field", "box"
    )

    private val inputFieldIntentRegex = Regex(
        "(?:\\b(?:kolom|kotak|input|pencarian|search\\s*bar|ketik|tulis|isi|textbox|edittext)\\b|" +
            "(?:ช่อง(?:ค้นหา|พิมพ์|ข้อความ|ป้อน)?|กล่องข้อความ|พิมพ์ข้อความ|เขียนข้อความ|ใส่ข้อความ|ช่องป้อน))"
    )

    private val buttonCommandMetaWords = setOf(
        "tolong", "coba", "sky", "skydive", "orb", "klik", "ketuk", "mengetuk", "pencet", "memencet",
        "tekan", "menekan", "pilih", "memilih", "pilihkan", "buka", "membuka", "tombol", "button",
        "btn", "ikon", "icon", "menu", "opsi", "itu", "ini", "yang", "ya", "aja", "saja", "dong",
        "nih", "deh", "dulu", "langsung", "untuk", "buat", "ke", "di", "dari", "pada", "tap",
        "click", "press", "select", "open", "the", "this", "that",
        "กรุณา", "ช่วย", "ลอง", "สกาย", "สกายไดรฟ์", "ออร์บ", "แตะ", "กด", "คลิก", "ปุ่ม",
        "ปุ่มกด", "ไอคอน", "ไอค่อน", "เมนู", "ตัวเลือก", "นั้น", "นี้", "อันนี้", "หน่อย",
        "สิ", "ครับ", "ค่ะ", "นะ", "เลย", "ตอนนี้", "ทันที", "สำหรับ", "กับ", "ให้", "ที่",
        "ใน", "ไป", "จาก", "บน"
    )

    private val primaryCtaAnchors = setOf(
        "beli", "voucher", "checkout", "bayar", "keranjang", "cart", "chat", "kirim", "send",
        "posting", "post", "unggah", "upload", "ikuti", "follow", "simpan", "save", "hapus",
        "delete", "lanjut", "masuk", "login", "daftar", "pesan", "order", "ulasan", "varian",
        "variasi", "kunjungi", "toko", "bagikan", "share", "komentar", "salin", "copy",
        "ซื้อ", "ซื้อเลย", "ซื้อตอนนี้", "สั่งซื้อ", "สั่งเลย", "ชำระเงิน", "ชำระ", "ชำระตอนนี้",
        "ตะกร้า", "เพิ่มลงตะกร้า", "แชท", "ส่ง", "ส่งข้อความ", "โพสต์", "เผยแพร่", "อัปโหลด",
        "ติดตาม", "บันทึก", "ลบ", "ลบออก", "ดำเนินการต่อ", "ถัดไป", "เข้าสู่ระบบ", "สมัครสมาชิก",
        "รีวิว", "ตัวเลือก", "เยี่ยมชม", "ร้านค้า", "แชร์", "แสดงความคิดเห็น", "คอมเมนต์",
        "คัดลอก", "ตรวจสอบ"
    )

    private val uiActionSynonyms: Map<String, Set<String>> = mapOf(
        "kirim" to setOf("kirim", "ส่ง", "send"),
        "ส่ง" to setOf("ส่ง", "send", "kirim"),
        "send" to setOf("send", "ส่ง", "kirim"),
        "cari" to setOf("cari", "ค้นหา", "ค้น", "หา", "search", "telusuri"),
        "ค้นหา" to setOf("ค้นหา", "ค้น", "หา", "search", "cari", "telusuri"),
        "search" to setOf("search", "ค้นหา", "ค้น", "หา", "cari", "telusuri"),
        "telusuri" to setOf("telusuri", "ค้นหา", "search", "cari"),
        "tutup" to setOf("tutup", "ปิด", "close", "batalkan", "cancel", "batal"),
        "ปิด" to setOf("ปิด", "close", "ยกเลิก", "cancel", "batal", "ปิดหน้า"),
        "close" to setOf("close", "ปิด", "tutup", "cancel", "ยกเลิก"),
        "batal" to setOf("batal", "batalkan", "cancel", "ยกเลิก", "ปิด"),
        "batalkan" to setOf("batalkan", "batal", "cancel", "ยกเลิก", "ปิด"),
        "ยกเลิก" to setOf("ยกเลิก", "cancel", "ปิด", "batal", "batalkan"),
        "cancel" to setOf("cancel", "ยกเลิก", "batalkan", "batal", "ปิด"),
        "hapus" to setOf("hapus", "ลบ", "ลบออก", "delete", "remove", "bersihkan", "ล้าง"),
        "ลบ" to setOf("ลบ", "ลบออก", "delete", "remove", "hapus", "ล้าง"),
        "delete" to setOf("delete", "ลบ", "ลบออก", "hapus", "remove"),
        "beli" to setOf("beli", "ซื้อ", "buy", "checkout", "สั่งซื้อ"),
        "ซื้อ" to setOf("ซื้อ", "ซื้อเลย", "buy", "checkout", "ชำระเงิน", "สั่งซื้อ"),
        "lanjut" to setOf("lanjut", "ถัดไป", "ต่อไป", "next", "continue"),
        "ถัดไป" to setOf("ถัดไป", "ต่อไป", "next", "continue", "lanjut"),
        "kembali" to setOf("kembali", "กลับ", "ย้อนกลับ", "back", "navigate"),
        "กลับ" to setOf("กลับ", "ย้อนกลับ", "back", "navigate", "kembali"),
        "buka" to setOf("buka", "เปิด", "open"),
        "เปิด" to setOf("เปิด", "open")
    )

    private val composePlaceholderTextRegex = Regex(
        "(?i)(?:\\b(?:ketik|tulis|type\\s+a?\\s*message|write\\s+a?\\s*(?:message|comment)|tambahkan\\s+komentar|add\\s+a?\\s*comment)\\b|" +
            "(?:พิมพ์(?:ข้อความ|ความคิดเห็น|คอมเมนต์)?|เขียน(?:ข้อความ|ความคิดเห็น|คอมเมนต์)?|แสดงความคิดเห็น|เพิ่มความคิดเห็น|เพิ่มคอมเมนต์))"
    )

    private val composePlaceholderViewIdRegex = Regex(
        "(?i)\\b(input|compose|edit|comment\\s*box|message\\s*box|search\\s*box|search\\s*bar|chat\\s*input)\\b"
    )

    private val submitButtonTokens = setOf("send", "kirim", "cari", "search", "telusuri", "submit", "ส่ง", "ค้นหา", "ค้น")

    private val negationOrPositionalOrComparativeRegex = Regex(
        "(?:\\b(jangan|bukan|selain|kecuali|sebelahnya|yang\\s+(?:pertama|kedua|ketiga|keempat|kiri|kanan|atas|bawah|teratas|terakhir)|" +
            "sebelah\\s+(?:kiri|kanan)|paling\\s+(?:murah|mahal|atas|bawah|laris|dekat|baru)|" +
            "termurah|termahal|terlaris|terdekat|terbaru|nomor\\s+\\d+)\\b|" +
            "(?:อย่า|ไม่ใช่|ไม่เอา|ยกเว้น|นอกจาก|ข้างๆ|ข้าง(?:ซ้าย|ขวา)|ด้าน(?:ซ้าย|ขวา|บน|ล่าง)|ทาง(?:ซ้าย|ขวา)|" +
            "(?:อัน|คัน|ตัว|ชิ้น|รายการ|เครื่อง)?(?:แรก|ที่\\s*(?:1|2|3|4|5)|ที่หนึ่ง|ที่สอง|ที่สาม|ที่สี่)|" +
            "บนสุด|ล่างสุด|อันดับ\\s*\\d+|หมายเลข\\s*\\d+|เลขที่\\s*\\d+|" +
            "ถูกที่สุด|แพงที่สุด|ขายดีที่สุด|ใกล้ที่สุด|ใหม่ที่สุด|ถูกสุด|แพงสุด|ขายดีสุด|ใกล้สุด|ใหม่สุด|สูงสุด|ต่ำสุด))"
    )

    /**
     * Multi-token fuzzy target search used by `scroll_and_find`:
     * - ALWAYS excludes `isEditable` search bars unless `excludeEditable == false` so Sky NEVER
     *   taps its own search box at scroll 0!
     * - Matches product/contact/video titles even across punctuation/hyphens or inserted words
     *   (e.g. query "Ofero Magical 3 Pro" matches "SEPEDA LISTRIK OFERO MAGICAL-3 LIT PRO")!
     */
    fun findBestMatches(
        nodes: List<UiNode>,
        query: String,
        excludeEditable: Boolean = true
    ): List<UiNode> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()
        val queryLower = cleanQuery.lowercase(Locale.ROOT)
        val queryTokens = tokenizeNormalized(cleanQuery).filter { it.length >= 2 || it.all { c -> c.isDigit() } }
        if (queryTokens.isEmpty()) return emptyList()

        val eligible = nodes.filter { n -> !excludeEditable || !n.isEditable }

        // Pass 1: Fast exact substring match (preferring clickable cards/rows)
        val exact = eligible.filter { n ->
            n.displayLabel.lowercase(Locale.ROOT).contains(queryLower) ||
                n.text.lowercase(Locale.ROOT).contains(queryLower) ||
                n.contentDescription.lowercase(Locale.ROOT).contains(queryLower)
        }
        if (exact.isNotEmpty()) {
            return exact.sortedWith(
                compareByDescending<UiNode> { it.isClickable }
                    .thenBy { it.boundsPx.top }
            )
        }

        // Pass 2: Normalized multi-token match (handles hyphens, underscores, camelCase like send_btn / buttonSend)
        val minRequired = if (queryTokens.size <= 2) queryTokens.size else maxOf(2, (queryTokens.size * 0.75f).toInt())
        val tokenMatches = eligible.mapNotNull { n ->
            val nodeTokens = tokenizeNormalized("${n.text} ${n.contentDescription} ${n.viewId} ${n.displayLabel}")
            if (nodeTokens.isEmpty()) return@mapNotNull null
            var matched = 0
            for (qt in queryTokens) {
                if (nodeTokens.any { matchesToken(it, qt) }) matched++
            }
            if (matched >= minRequired) (n to matched) else null
        }.sortedWith(
            compareByDescending<Pair<UiNode, Int>> { it.second }
                .thenByDescending { it.first.isClickable }
                .thenBy { it.first.boundsPx.area }
                .thenBy { it.first.boundsPx.top }
        ).map { it.first }
        if (tokenMatches.isNotEmpty()) return tokenMatches

        // Pass 3: Safe bilingual UI-action synonym fallback ONLY when every query token is a known UI action word
        // (e.g. "Kirim" -> Shopee/WA "send_btn" / "btn_send", "Tutup" -> "Batalkan" / "close")
        val meaningfulQueryTokens = queryTokens.filter { it !in setOf("tombol", "ikon", "icon", "button", "btn", "ปุ่ม", "ไอคอน", "ไอค่อน") }
        if (meaningfulQueryTokens.isNotEmpty() && meaningfulQueryTokens.all { it in uiActionSynonyms }) {
            return eligible.mapNotNull { n ->
                val nodeTokens = tokenizeNormalized("${n.text} ${n.contentDescription} ${n.viewId} ${n.displayLabel}")
                if (nodeTokens.isEmpty()) return@mapNotNull null
                var matched = 0
                for (qt in meaningfulQueryTokens) {
                    val syns = uiActionSynonyms[qt].orEmpty()
                    if (syns.any { syn -> nodeTokens.any { matchesToken(it, syn) } }) matched++
                }
                if (matched >= meaningfulQueryTokens.size) (n to matched) else null
            }.sortedWith(
                compareByDescending<Pair<UiNode, Int>> { it.second }
                    .thenByDescending { it.first.isClickable }
                    .thenBy { it.first.boundsPx.area }
                    .thenBy { it.first.boundsPx.top }
            ).map { it.first }
        }

        return emptyList()
    }

    /**
     * Returns true when [node] is an actual editable field or an explicit clickable compose/search
     * placeholder (and NEVER a product card or image wrapper, preventing stale-ID mis-taps during TypeText).
     */
    fun isComposeOrSearchPlaceholder(node: UiNode): Boolean {
        if (node.isEditable) return true
        if (!node.isClickable || node.isAggregatedCard) return false
        val normalizedLabel = normalizeCaseAndSeparators("${node.text} ${node.contentDescription} ${node.displayLabel}")
        val normalizedId = normalizeCaseAndSeparators(node.viewId)
        return composePlaceholderTextRegex.containsMatchIn(normalizedLabel) ||
            composePlaceholderViewIdRegex.containsMatchIn(normalizedId)
    }

    /**
     * Finds the clickable Send/Submit/Search icon or button on the same row as the active input box,
     * supporting normalized labels & viewIds such as `send_btn`, `btn_send`, `Kirim`, `Cari`, `Search`.
     */
    fun findSubmitButtonForInput(nodes: List<UiNode>, inputBoundsPx: NodeRect?): UiNode? {
        return nodes
            .filter { n ->
                if (!n.isClickable || n.isEditable || n.isAggregatedCard) return@filter false
                val sameRow = inputBoundsPx == null ||
                    inputBoundsPx.width <= 0 ||
                    (abs(n.boundsPx.centerY - inputBoundsPx.centerY) <= 150 &&
                        n.boundsPx.centerX >= inputBoundsPx.left)
                if (!sameRow) return@filter false
                val toks = tokenizeNormalized("${n.text} ${n.contentDescription} ${n.viewId} ${n.displayLabel}")
                toks.any { it in submitButtonTokens } ||
                    n.displayLabel.trim().equals("go", ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<UiNode> {
                    val exactLbl = nTextOrDesc(it).lowercase(Locale.ROOT)
                    exactLbl in setOf("kirim", "send", "cari", "search", "ส่ง", "ค้นหา", "ค้น")
                }
                    .thenByDescending { it.boundsPx.centerX }
            )
            .firstOrNull()
    }

    private fun nTextOrDesc(node: UiNode): String =
        node.text.ifBlank { node.contentDescription }.trim()

    /**
     * Verifies whether [typedText] is still sitting unsent inside any editable input node in [nodes].
     */
    fun isTextStillPresentInInput(nodes: List<UiNode>, typedText: String): Boolean {
        val clean = typedText.trim().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return false
        return nodes.any { n ->
            if (!n.isEditable) return@any false
            val cur = n.text.trim().replace(Regex("\\s+"), " ")
            cur.isNotBlank() && (
                cur.equals(clean, ignoreCase = true) ||
                    (clean.length >= 10 && cur.contains(clean, ignoreCase = true))
                )
        }
    }

    /**
     * Distinguishes a completed Search-bar submission (where the search results page keeps showing
     * the query string inside the top search bar!) from an UNSENT Chat message still stuck in a compose box.
     */
    fun isSearchSubmissionSucceeded(
        preSnap: ScreenSnapshot,
        postSnap: ScreenSnapshot,
        tappedSubmitBtn: UiNode?
    ): Boolean {
        val submitTokens = tappedSubmitBtn?.let {
            tokenizeNormalized("${it.text} ${it.contentDescription} ${it.viewId} ${it.displayLabel}")
        }.orEmpty()
        val explicitChatSend = "kirim" in submitTokens || "send" in submitTokens || "ส่ง" in submitTokens || submitTokens.any { it.contains("ส่ง") }
        if (explicitChatSend) return false

        val explicitSearchBtn = "cari" in submitTokens || "search" in submitTokens || "telusuri" in submitTokens || submitTokens.any { it.contains("ค้นหา") || it == "ค้น" }
        val activeEditables = postSnap.nodes.filter { it.isEditable }
        val inTopSearchBar = activeEditables.any { it.boundsNorm.centerY in 1..280 } &&
            activeEditables.none { n ->
                val t = tokenizeNormalized("${n.text} ${n.contentDescription} ${n.viewId}")
                "pesan" in t || "komentar" in t || "message" in t || "comment" in t ||
                    t.any { it.contains("ข้อความ") || it.contains("คอมเมนต์") || it.contains("ความคิดเห็น") }
            }
        if (!explicitSearchBtn && !inTopSearchBar) return false

        val preLabels = preSnap.nodes.filter { !it.isEditable }.take(12).map { it.displayLabel.trim() }
        val postLabels = postSnap.nodes.filter { !it.isEditable }.take(12).map { it.displayLabel.trim() }
        val contentChanged = preSnap.packageName != postSnap.packageName ||
            (postLabels.isNotEmpty() && postLabels != preLabels)
        val keyboardClosed = preSnap.isKeyboardOpen && !postSnap.isKeyboardOpen
        val editLostFocus = preSnap.nodes.any { it.isEditable && it.isFocused } &&
            postSnap.nodes.none { it.isEditable && it.isFocused }
        return contentChanged || keyboardClosed || editLostFocus
    }

    /**
     * Checks whether [candidate] could plausibly correspond to [targetText] when falling back by `som_id`.
     * Allows unlabeled icons or matching/synonymous tokens, and rejects clear label mismatches
     * (e.g. "Kembali" when targeting "Kirim").
     */
    fun isNodeCompatibleWithTarget(candidate: UiNode, targetText: String): Boolean {
        if (targetText.isBlank()) return true
        val candTokens = tokenizeNormalized("${candidate.text} ${candidate.contentDescription} ${candidate.viewId} ${candidate.displayLabel}")
        if (candTokens.isEmpty() || candidate.isUnlabeled && candidate.viewId.isBlank()) return true
        val targetTokens = tokenizeNormalized(targetText).filter { it !in genericTapStopWords || it in uiActionSynonyms }
        if (targetTokens.isEmpty()) return true
        return targetTokens.any { qt ->
            val syns = uiActionSynonyms[qt] ?: setOf(qt)
            syns.any { syn -> candTokens.any { matchesToken(it, syn) } }
        }
    }

    /**
     * Verifies whether [chosenNode] semantically matches the named target in [targetText] / [reason]
     * (or [userUtterance]), and if [chosenNode] clearly mismatches while a high-confidence matching
     * interactive element exists on the SAME live screen, re-locks to the true matching target before tapping!
     */
    fun verifyAndGroundSemanticTarget(
        chosenNode: UiNode,
        snapshot: ScreenSnapshot,
        targetText: String = "",
        reason: String = "",
        userUtterance: String = ""
    ): SemanticResolution {
        val nodes = snapshot.nodes
        if (nodes.size < 2) return SemanticResolution(chosenNode)

        val explicitTargetProvided = targetText.isNotBlank()
        // NEVER override negated ("jangan Ofero"), positional ("yang pertama/kiri"), or comparative ("paling murah") taps
        // unless explicit `targetText` was supplied by the AI!
        if (!explicitTargetProvided &&
            (negationOrPositionalOrComparativeRegex.containsMatchIn(userUtterance.lowercase(Locale.ROOT)) ||
                negationOrPositionalOrComparativeRegex.containsMatchIn(reason.lowercase(Locale.ROOT)))
        ) {
            return SemanticResolution(chosenNode)
        }

        val combinedHintLower = "$targetText $reason $userUtterance".lowercase(Locale.ROOT)
        val wantsInputField = inputFieldIntentRegex.containsMatchIn(combinedHintLower)

        val screenW = snapshot.geometry.widthPx.coerceAtLeast(1)
        val screenH = snapshot.geometry.heightPx.coerceAtLeast(1)

        // Precompute rich text for each node (including spatially contained child text for card containers)
        fun effectiveTextFor(node: UiNode): String {
            val own = buildString {
                if (node.text.isNotBlank()) append(node.text).append(' ')
                if (node.contentDescription.isNotBlank()) append(node.contentDescription).append(' ')
            }.trim()
            val isHugeWrapper = node.boundsPx.width >= (screenW * 0.88f) && node.boundsPx.height >= (screenH * 0.65f)
            if (isHugeWrapper) return own
            val childrenInside = nodes.filter { child ->
                child.somId != node.somId &&
                    (child.text.isNotBlank() || child.contentDescription.isNotBlank()) &&
                    child.boundsPx.width <= node.boundsPx.width + 12 &&
                    child.boundsPx.height <= node.boundsPx.height + 12 &&
                    child.boundsPx.centerX in node.boundsPx.left..node.boundsPx.right &&
                    child.boundsPx.centerY in node.boundsPx.top..node.boundsPx.bottom
            }
            if (childrenInside.isEmpty()) return own
            return buildString {
                if (own.isNotBlank()) append(own).append(' ')
                childrenInside.forEach { c ->
                    if (c.text.isNotBlank()) append(c.text).append(' ')
                    if (c.contentDescription.isNotBlank()) append(c.contentDescription).append(' ')
                }
            }.trim()
        }

        // =====================================================================
        // PASS A: Direct CTA / Button-Label Grounding (runs BEFORE entity stopword stripping!)
        // Catches misread JPEG SoM numbers on unlabeled icons (e.g. tapping unlabeled [14] 'Item'
        // Chat icon when user said "Beli dengan voucher" / target_text="Beli Sekarang" and [21]
        // "Beli Dengan Voucher · Rp356.400" is visibly clickable on the exact same screen!).
        // =====================================================================
        val chosenEffText = effectiveTextFor(chosenNode)
        val chosenEffLower = chosenEffText.lowercase(Locale.ROOT)
        val chosenEffTokens = tokenizeNormalized(chosenEffText)
        val isPositionalOrNegated = negationOrPositionalOrComparativeRegex.containsMatchIn(userUtterance.lowercase(Locale.ROOT)) ||
            negationOrPositionalOrComparativeRegex.containsMatchIn(reason.lowercase(Locale.ROOT))

        if (!isPositionalOrNegated) {
            val ctaCandidates = nodes.filter { n ->
                n.somId != chosenNode.somId &&
                    (n.isClickable || n.isVisualControl || n.isEditable) &&
                    (wantsInputField || !n.isEditable) &&
                    !(n.boundsPx.width >= (screenW * 0.88f) && n.boundsPx.height >= (screenH * 0.65f)) &&
                    (n.text.isNotBlank() || n.contentDescription.isNotBlank())
            }
            fun tryRelockByButtonPhrase(rawPhrase: String, allowSingleCtaAnchorWhenChosenUnlabeled: Boolean): UiNode? {
                val cleanedTokens = tokenizeNormalized(rawPhrase).filter { it !in buttonCommandMetaWords }
                if (cleanedTokens.isEmpty()) return null
                val cleanPhrase = cleanedTokens.joinToString(" ")
                val sigTokens = cleanedTokens.filter { it.length >= 3 && it !in setOf("dengan", "yang", "dan", "atau", "dari", "pada", "กับ", "ที่", "และ", "หรือ", "จาก", "ของ", "ให้", "ใน") }
                if (sigTokens.isEmpty()) return null

                // If chosenNode ALREADY matches this button phrase or its CTA anchor, keep chosenNode!
                val chosenMatchesPhrase = (cleanPhrase.length >= 4 && chosenEffLower.contains(cleanPhrase)) ||
                    (sigTokens.size >= 2 && sigTokens.all { st -> chosenEffTokens.any { matchesToken(it, st) } }) ||
                    (sigTokens.any { it in primaryCtaAnchors && chosenEffTokens.contains(it) })
                if (chosenMatchesPhrase) return null

                // 1. Exact phrase or 100% multi-token match on a labeled clickable button (e.g. "beli dengan voucher")
                val strongHits = ctaCandidates.mapNotNull { n ->
                    val nEff = effectiveTextFor(n)
                    val nLower = nEff.lowercase(Locale.ROOT)
                    val nToks = tokenizeNormalized(nEff)
                    val exactSub = cleanPhrase.length >= 4 && nLower.contains(cleanPhrase)
                    val allSigMatch = sigTokens.size >= 2 && sigTokens.all { st -> nToks.any { matchesToken(it, st) } }
                    val score = when {
                        exactSub -> 100 + sigTokens.size * 10
                        allSigMatch -> 80 + sigTokens.size * 10
                        else -> 0
                    }
                    if (score > 0) (n to score) else null
                }.sortedWith(
                    compareByDescending<Pair<UiNode, Int>> { it.second }
                        .thenByDescending { it.first.isClickable }
                        .thenBy { it.first.boundsPx.width.toLong() * it.first.boundsPx.height.toLong() }
                )
                if (strongHits.isNotEmpty()) return strongHits.first().first

                // 2. When chosenNode is COMPLETELY UNLABELED (e.g. [14] 'Item') and target/utterance names a
                //    concrete CTA button ("Beli Sekarang" / "Keranjang" / "Checkout"), lock onto the unique
                //    matching CTA button on screen ("Beli Dengan Voucher · Rp356.400")!
                if (allowSingleCtaAnchorWhenChosenUnlabeled && chosenEffText.isBlank()) {
                    val anchors = sigTokens.filter { it in primaryCtaAnchors }
                    if (anchors.isNotEmpty()) {
                        val anchorHits = ctaCandidates.filter { n ->
                            val nToks = tokenizeNormalized(effectiveTextFor(n))
                            anchors.any { a -> a in nToks }
                        }
                        if (anchorHits.size == 1) return anchorHits.first()
                        // If multiple contain the anchor (e.g. promo text + button), prefer clickable bottom CTA
                        val bottomClickable = anchorHits.filter { it.isClickable && !it.isAggregatedCard }
                        if (bottomClickable.size == 1) return bottomClickable.first()
                    }
                }
                return null
            }

            // Priority 1: User's exact spoken button label ("Beli dengan voucher")
            // Priority 2: AI's explicit target_text ("Beli Sekarang")
            val directHit = tryRelockByButtonPhrase(userUtterance, allowSingleCtaAnchorWhenChosenUnlabeled = true)
                ?: if (explicitTargetProvided) {
                    tryRelockByButtonPhrase(targetText, allowSingleCtaAnchorWhenChosenUnlabeled = true)
                } else null
            if (directHit != null) {
                val note = "SEMANTIC GUARD (CTA) re-locked #${chosenNode.somId} ('${chosenNode.displayLabel.take(32)}') -> " +
                    "#${directHit.somId} ('${directHit.displayLabel.take(40)}')"
                return SemanticResolution(
                    resolvedNode = directHit,
                    wasCorrected = true,
                    correctionNote = note
                )
            }
        }

        val primarySource = targetText.trim().ifBlank { reason.trim() }
        val primaryTokens = extractDistinctiveTokens(primarySource)
        // CRITICAL ANTI-HIJACK: If AI provided a non-blank generic action reason ("Ketuk tombol kirim",
        // "Ketuk tombol tutup", "Ketuk keranjang") that stripped to 0 distinctive entity tokens,
        // NEVER fall back to userUtterance (prevents hijacking "Kirim" -> contact header "Rizky"
        // or "[X]" -> banner "Promo Samsung"!).
        val intentTokens = when {
            primaryTokens.isNotEmpty() -> primaryTokens
            primarySource.isBlank() -> extractDistinctiveTokens(userUtterance)
            else -> return SemanticResolution(chosenNode)
        }

        // Skip generic/positional clicks (e.g. "Ketuk tombol kembali", "Pencet yang kiri")
        val hasStrongSingleEntity = intentTokens.size == 1 &&
            (explicitTargetProvided || intentTokens.first().length >= 5)
        if (intentTokens.size < 2 && !hasStrongSingleEntity) {
            return SemanticResolution(chosenNode)
        }

        val nodeTokenSets = nodes.associate { n ->
            n.somId to tokenizeNormalized(effectiveTextFor(n))
        }

        // Compute discriminative IDF-style weight for each intent token across the current screen:
        // Shared category words (e.g. "sepeda", "listrik" on every Shopee card) get low weight (0.45),
        // while rare model/entity tokens ("ofero", "magical", "3", "pro", "dafa") get high weight (3.0)!
        val tokenWeights = intentTokens.associateWith { tok ->
            val docFreq = nodeTokenSets.values.count { tokSet -> tokSet.any { matchesToken(it, tok) } }
            when {
                docFreq <= 2 -> 3.0f
                docFreq <= 4 -> 1.8f
                else -> 0.45f
            }
        }
        val maxPossibleWeight = tokenWeights.values.sum().coerceAtLeast(0.1f)

        data class MatchScore(val score: Float, val matchedCount: Int, val rareMatchedCount: Int, val strongAlphaMatched: Boolean)

        fun scoreNode(node: UiNode): MatchScore {
            val toks = nodeTokenSets[node.somId].orEmpty()
            if (toks.isEmpty()) return MatchScore(0f, 0, 0, false)
            var score = 0f
            var matched = 0
            var rareMatched = 0
            var strongAlpha = false
            for (intentTok in intentTokens) {
                if (toks.any { matchesToken(it, intentTok) }) {
                    val w = tokenWeights[intentTok] ?: 1.0f
                    score += w
                    matched++
                    if (w >= 1.8f) rareMatched++
                    if (intentTok.length >= 4 && intentTok.any { it.isLetter() }) strongAlpha = true
                }
            }
            return MatchScore(score, matched, rareMatched, strongAlpha)
        }

        val chosenScore = scoreNode(chosenNode)
        val chosenCoverage = chosenScore.score / maxPossibleWeight
        // Chosen node already matches well -> keep immediately with zero extra work!
        if (chosenCoverage >= 0.55f || (chosenScore.rareMatchedCount >= 2 && chosenCoverage >= 0.45f)) {
            return SemanticResolution(chosenNode)
        }

        // Evaluate alternative visible INTERACTIVE targets on the exact same screen
        // (skipping search boxes, full-screen wrappers, and non-clickable passive TextViews!)
        val bestCandidate = nodes
            .asSequence()
            .filter { n -> n.somId != chosenNode.somId }
            .filter { n -> n.isClickable || n.isVisualControl || n.isEditable }
            .filter { n -> wantsInputField || !n.isEditable }
            .filterNot { n -> n.boundsPx.width >= (screenW * 0.88f) && n.boundsPx.height >= (screenH * 0.65f) }
            .filter { n -> n.text.isNotBlank() || n.contentDescription.isNotBlank() }
            .map { n -> n to scoreNode(n) }
            .filter { (_, s) ->
                val cov = s.score / maxPossibleWeight
                s.strongAlphaMatched &&
                    s.score >= 3.0f &&
                    s.score >= chosenScore.score + 2.5f &&
                    (cov >= 0.60f || s.rareMatchedCount >= 2)
            }
            // Prefer highest semantic score, then prefer more specific (smaller) product title/card over huge containers
            .sortedWith(
                compareByDescending<Pair<UiNode, MatchScore>> { it.second.score }
                    .thenByDescending { it.second.rareMatchedCount }
                    .thenByDescending { it.first.isClickable }
                    .thenBy { it.first.boundsPx.width.toLong() * it.first.boundsPx.height.toLong() }
            )
            .firstOrNull()
            ?: return SemanticResolution(chosenNode)

        val betterNode = bestCandidate.first
        val note = "SEMANTIC GUARD re-locked #${chosenNode.somId} ('${chosenNode.displayLabel.take(32)}') -> " +
            "#${betterNode.somId} ('${betterNode.displayLabel.take(40)}')"
        return SemanticResolution(
            resolvedNode = betterNode,
            wasCorrected = true,
            correctionNote = note
        )
    }

    private fun normalizeCaseAndSeparators(raw: String): String =
        raw.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0E00-\\u0E7F\\s]"), " ")

    private fun extractDistinctiveTokens(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return normalizeCaseAndSeparators(raw)
            .split(Regex("\\s+"))
            .filter { tok ->
                tok.isNotBlank() &&
                    tok !in genericTapStopWords &&
                    (tok.length >= 2 || tok.all { it.isDigit() })
            }
            .distinct()
    }

    private fun tokenizeNormalized(raw: String): Set<String> {
        if (raw.isBlank()) return emptySet()
        return normalizeCaseAndSeparators(raw)
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .toSet()
    }

    private fun matchesToken(nodeToken: String, intentToken: String): Boolean {
        if (nodeToken == intentToken) return true
        // Thai script has no word spaces: allow safe substring matching when both tokens are Thai
        val nodeHasThai = nodeToken.any { it.code in 0x0E00..0x0E7F }
        val intentHasThai = intentToken.any { it.code in 0x0E00..0x0E7F }
        if (nodeHasThai && intentHasThai) {
            val shorter = if (nodeToken.length <= intentToken.length) nodeToken else intentToken
            val longer = if (nodeToken.length <= intentToken.length) intentToken else nodeToken
            if (shorter.length >= 2 && longer.contains(shorter)) return true
        }
        // Strict prefix match only for >=5-char tokens with >=72% length similarity
        // (prevents false matches like "toko"<->"tokopedia", "kirim"<->"kiriman", "suka"<->"sukabumi"!)
        val minLen = minOf(nodeToken.length, intentToken.length)
        val maxLen = maxOf(nodeToken.length, intentToken.length)
        if (minLen >= 5 && (minLen.toFloat() / maxLen.toFloat()) >= 0.72f) {
            if (nodeToken.startsWith(intentToken) || intentToken.startsWith(nodeToken)) return true
        }
        return false
    }

    private fun normalizeLabelText(raw: String): String =
        raw.replace(Regex("[\\u00A0\\u202F\\u2009\\u2007\\s]+"), " ").trim()

    fun resolveBeforeTouch(origNode: UiNode, liveSnapshot: ScreenSnapshot): LockResult {
        if (liveSnapshot.nodes.isEmpty()) {
            return LockResult.Locked(origNode, shiftedPx = 0)
        }
        val origLabel = normalizeLabelText(origNode.displayLabel)
        val origTextNorm = normalizeLabelText(origNode.text)
        val origDescNorm = normalizeLabelText(origNode.contentDescription)
        val origCx = origNode.boundsPx.centerX
        val origCy = origNode.boundsPx.centerY
        val hasMeaningfulLabel = origLabel.isNotBlank() &&
            !origLabel.equals(origNode.role, ignoreCase = true) &&
            !origLabel.equals(origNode.viewId.substringAfterLast('/'), ignoreCase = true)

        if (hasMeaningfulLabel) {
            // Pass 1: Full-screen exact match on normalized label/text/desc (handles Android \u202F thin-spaces in "7.35 PM"!)
            val exactMatches = liveSnapshot.nodes.filter { live ->
                normalizeLabelText(live.displayLabel).equals(origLabel, ignoreCase = true) ||
                    (origTextNorm.isNotBlank() && normalizeLabelText(live.text).equals(origTextNorm, ignoreCase = true)) ||
                    (origDescNorm.isNotBlank() && normalizeLabelText(live.contentDescription).equals(origDescNorm, ignoreCase = true))
            }
            if (exactMatches.isNotEmpty()) {
                val best = exactMatches.minBy { distancePx(it, origCx, origCy) }
                val dist = distancePx(best, origCx, origCy)
                // Guard against repeated generic buttons ("Ikuti", "Tambah", "Hapus", "Beli"):
                // if multiple identical labels exist on screen, require a reasonable shift distance <= 680px!
                if (exactMatches.size == 1 || dist <= 680) {
                    return LockResult.Locked(best, dist)
                }
            }

            // Pass 2: Primary segment match for dynamic chat rows (e.g. "Dafa · 19:30 · Halo" -> "Dafa · 19:31 · Baru!")
            val primarySegment = origNode.text.substringBefore(" · ").trim()
                .ifBlank { origLabel.substringBefore(" · ").substringBefore(" (").trim() }
            if (primarySegment.length >= 3) {
                val partialMatches = liveSnapshot.nodes.filter { live ->
                    val livePrimary = live.text.substringBefore(" · ").trim()
                        .ifBlank { live.displayLabel.substringBefore(" · ").substringBefore(" (").trim() }
                    livePrimary.equals(primarySegment, ignoreCase = true) ||
                        (primarySegment.length >= 5 && live.displayLabel.contains(primarySegment, ignoreCase = true))
                }
                if (partialMatches.isNotEmpty()) {
                    val best = partialMatches.minBy { distancePx(it, origCx, origCy) }
                    val dist = distancePx(best, origCx, origCy)
                    if (partialMatches.size == 1 || dist <= 680) {
                        return LockResult.Locked(best, dist)
                    }
                }
            }

            // Pass 3 (Dynamic-Label Fallback): Handles in-place dynamic labels that mutate within 200ms
            // (e.g. video timer "Putar 01:23" -> "Putar 01:24", badge "Keranjang (2)" -> "Keranjang (3)",
            // or toggle "Tidak dipilih" -> "Dipilih") via exact same viewId + tight bounding box!
            if (origNode.viewId.isNotBlank()) {
                val samePlaceById = liveSnapshot.nodes.firstOrNull { live ->
                    live.viewId == origNode.viewId &&
                        abs(live.boundsPx.centerX - origCx) <= 55 &&
                        abs(live.boundsPx.centerY - origCy) <= 55
                }
                if (samePlaceById != null) {
                    return LockResult.Locked(samePlaceById, distancePx(samePlaceById, origCx, origCy))
                }
            }

            // CRITICAL ANTI-MISCLICK: Labeled target ("Dafa") disappeared or scrolled off-screen -> NEVER tap stale XY!
            return LockResult.MovedOffScreen(origLabel.take(50))
        }

        // Unlabeled icon / visual control: match by viewId nearby, or same clickable box
        if (origNode.viewId.isNotBlank()) {
            val idMatches = liveSnapshot.nodes.filter { live ->
                live.viewId == origNode.viewId &&
                    abs(live.boundsPx.centerX - origCx) <= 140 &&
                    abs(live.boundsPx.centerY - origCy) <= 220
            }
            if (idMatches.isNotEmpty()) {
                val best = idMatches.minBy { distancePx(it, origCx, origCy) }
                return LockResult.Locked(best, distancePx(best, origCx, origCy))
            }
        }

        val boxMatch = liveSnapshot.nodes.firstOrNull { live ->
            (live.isClickable || live.isVisualControl || live.isEditable) &&
                abs(live.boundsPx.centerX - origCx) <= 48 &&
                abs(live.boundsPx.centerY - origCy) <= 48
        }
        return if (boxMatch != null) {
            LockResult.Locked(boxMatch, distancePx(boxMatch, origCx, origCy))
        } else {
            LockResult.MovedOffScreen(origLabel.ifBlank { "องค์ประกอบ #${origNode.somId}" })
        }
    }

    private fun distancePx(node: UiNode, cx: Int, cy: Int): Int {
        return hypot(
            (node.boundsPx.centerX - cx).toDouble(),
            (node.boundsPx.centerY - cy).toDouble()
        ).toInt()
    }
}
