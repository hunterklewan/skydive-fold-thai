package com.skydive.fold.core.routing

import com.skydive.fold.core.config.AgentMode
import com.skydive.fold.core.device.QuickUtilityEngine
import com.skydive.fold.core.perception.UiNode
import java.net.URLEncoder
import java.util.Locale

enum class ActionRiskLevel {
    NONE,
    MEDIUM_COUNTDOWN,
    HIGH_HARD_CONFIRM
}

data class FastPathMatch(
    val action: AgentAction,
    val shouldContinueToCloudAfter: Boolean = false,
    val confidence: Float = 1.0f
)

/**
 * LAYER 0: Instant Local Fast-Path (Rp 0, <0.25s) inspired by @redp314.
 * Handles deterministic Android device/hardware controls (volume, media, torch, alarm, timer,
 * screenshot, lock, split-screen, brightness, status), system navigation, app launches, deep
 * search intents, and direct Accessibility Tree taps/typing without touching any LLM.
 */
object FastPathEngine {

    private val sensitiveKeywords = listOf(
        "bayar", "pay", "checkout", "transfer", "kirim uang", "send money",
        "konfirmasi pembayaran", "confirm payment", "hapus", "delete", "remove",
        "lanjut bayar", "pesan sekarang",
        "buat pesanan", "place order", "reset", "factory", "uninstall", "copot pemasangan",
        "tarik tunai", "top up", "hapus akun", "delete account", "logout", "keluar akun",
        "blokir", "block user", "batalkan pesanan", "cancel order", "unfollow",
        // Thai sensitive keywords (financial / destructive)
        "ชำระเงิน", "ชำระ", "จ่ายเงิน", "จ่าย", "โอนเงิน", "โอน", "ส่งเงิน", "ยืนยันการชำระเงิน",
        "ยืนยันการชำระ", "ยืนยันการโอน", "ลบ", "ลบบัญชี", "ลบข้อมูล", "ล้างเครื่อง", "รีเซ็ต",
        "ถอนเงิน", "เติมเงิน", "เติมวอลเล็ต", "ออกจากระบบ", "บล็อก", "บล็อกผู้ใช้",
        "ยกเลิกคำสั่งซื้อ", "เลิกติดตาม", "สั่งซื้อเลย", "ทำรายการ", "ยืนยันรายการ"
    )

    private val sensitiveViewIds = setOf(
        "btn_pay", "pay_button", "button_pay", "btn_checkout", "checkout_button",
        "btn_transfer", "btn_delete", "delete_button", "btn_remove_account"
    )

    private val mediumCountdownKeywords = listOf(
        "kirim", "send", "kirim pesan", "send message", "kirim komentar",
        "posting", "post", "tweet", "publikasikan", "publish",
        "unggah", "upload", "cerita anda", "your story",
        // Thai outbound social/messaging
        "ส่ง", "ส่งข้อความ", "ส่งคอมเมนต์", "ความคิดเห็น", "โพสต์", "เผยแพร่", "อัปโหลด",
        "อัพโหลด", "เรื่องราวของคุณ", "สตอรี่ของคุณ"
    )

    private val mediumCountdownViewIds = setOf(
        "send", "btn_send", "send_button", "send_btn", "post_button", "btn_post",
        "publish_button", "button_tweet", "composer_post_button", "share_story_button"
    )

    private val nonTransactionalReadOnlyRegex = Regex(
        "(?:\\b(my\\s+orders?|order\\s+history|track\\s+order|sort\\s+order|pre[-\\s]?order|" +
            "bayar\\s+di\\s+tempat|cara\\s+bayar|metode\\s+bayar|cod|" +
            "hapus\\s+filter|remove\\s+filter|hapus\\s+riwayat|clear\\s+history|" +
            "delete\\s+draft|hapus\\s+draf|remove\\s+from\\s+cart|hapus\\s+dari\\s+keranjang|" +
            "daftar\\s+pesanan|pesanan\\s+saya|riwayat\\s+pesanan)\\b|" +
            "(?:คำสั่งซื้อของฉัน|ประวัติการสั่งซื้อ|ติดตามคำสั่งซื้อ|ชำระเงินปลายทาง|เก็บเงินปลายทาง|" +
            "วิธีชำระเงิน|วิธีการชำระเงิน|ช่องทางการชำระเงิน|ลบตัวกรอง|ลบประวัติ|ล้างประวัติ|" +
            "ลบร่าง|นำออกจากตะกร้า|ลบออกจากตะกร้า|รายการคำสั่งซื้อ|ประวัติคำสั่งซื้อ|คำสั่งซื้อของฉัน))"
    )

    private val nonOutboundMediumRegex = Regex(
        "(?:\\b(postingan|posts|terkirim|sent\\s+items|kotak\\s+keluar|riwayat|history|" +
            "daftar\\s+pesanan|pesanan\\s+saya|jasa\\s+kirim|ongkos\\s+kirim|ongkir|" +
            "kirim\\s+ke\\s+alamat|kirim\\s+dari|kirim\\s+cepat|gratis\\s+kirim|" +
            "buat\\s+post\\w*|create\\s+post|tulis\\s+post\\w*|upload\\s+foto|unggah\\s+foto|" +
            "tambahkan\\s+ke\\s+cerita|add\\s+to\\s+story)\\b|" +
            "(?:โพสต์ของฉัน|ส่งแล้ว|กล่องขาออก|ประวัติ|ค่าจัดส่ง|ค่าส่ง|ส่งฟรี|จัดส่งฟรี|" +
            "ส่งถึงที่อยู่|ส่งจาก|ส่งด่วน|ส่งไว|สร้างโพสต์|เขียนโพสต์|อัปโหลดรูป|อัปโหลดภาพ|" +
            "เพิ่มในสตอรี่|เพิ่มลงสตอรี่|แชร์ไปยังเรื่องราว))"
    )

    private val homeStoryTrayViewIdRegex = Regex("(tray|avatar|reel_tray|story_ring|stories_tray)")

    val knownApps: Map<String, Pair<String, String>> = linkedMapOf(
        "whatsapp" to ("com.whatsapp" to "WhatsApp"),
        "wa" to ("com.whatsapp" to "WhatsApp"),
        "วอทส์แอพ" to ("com.whatsapp" to "WhatsApp"),
        "วอทส์แอป" to ("com.whatsapp" to "WhatsApp"),
        "วอตส์แอป" to ("com.whatsapp" to "WhatsApp"),
        "แวทแอป" to ("com.whatsapp" to "WhatsApp"),
        "maps" to ("com.google.android.apps.maps" to "Google Maps"),
        "google maps" to ("com.google.android.apps.maps" to "Google Maps"),
        "peta" to ("com.google.android.apps.maps" to "Google Maps"),
        "แผนที่" to ("com.google.android.apps.maps" to "Google Maps"),
        "กูเกิลแมพ" to ("com.google.android.apps.maps" to "Google Maps"),
        "youtube" to ("com.google.android.youtube" to "YouTube"),
        "yt" to ("com.google.android.youtube" to "YouTube"),
        "ยูทูบ" to ("com.google.android.youtube" to "YouTube"),
        "ยูทูป" to ("com.google.android.youtube" to "YouTube"),
        "youtube music" to ("com.google.android.apps.youtube.music" to "YouTube Music"),
        "yt music" to ("com.google.android.apps.youtube.music" to "YouTube Music"),
        "ยูทูบมิวสิก" to ("com.google.android.apps.youtube.music" to "YouTube Music"),
        "chrome" to ("com.android.chrome" to "Chrome"),
        "browser" to ("com.android.chrome" to "Chrome"),
        "โครม" to ("com.android.chrome" to "Chrome"),
        "เบราว์เซอร์" to ("com.android.chrome" to "Chrome"),
        "google" to ("com.google.android.googlequicksearchbox" to "Google"),
        "กูเกิล" to ("com.google.android.googlequicksearchbox" to "Google"),
        "settings" to ("com.android.settings" to "ตั้งค่า"),
        "pengaturan" to ("com.android.settings" to "ตั้งค่า"),
        "setelan" to ("com.android.settings" to "ตั้งค่า"),
        "ตั้งค่า" to ("com.android.settings" to "ตั้งค่า"),
        "การตั้งค่า" to ("com.android.settings" to "ตั้งค่า"),
        "clock" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "jam" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "world clock" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "alarm" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "นาฬิกา" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "นาฬิกาปลุก" to ("com.sec.android.app.clockpackage" to "นาฬิกา"),
        "notes" to ("com.samsung.android.app.notes" to "Samsung Notes"),
        "catatan" to ("com.samsung.android.app.notes" to "Samsung Notes"),
        "samsung notes" to ("com.samsung.android.app.notes" to "Samsung Notes"),
        "โน้ต" to ("com.samsung.android.app.notes" to "Samsung Notes"),
        "บันทึก" to ("com.samsung.android.app.notes" to "Samsung Notes"),
        "calendar" to ("com.samsung.android.calendar" to "ปฏิทิน"),
        "kalender" to ("com.samsung.android.calendar" to "ปฏิทิน"),
        "ปฏิทิน" to ("com.samsung.android.calendar" to "ปฏิทิน"),
        "gallery" to ("com.sec.android.gallery3d" to "แกลเลอรี"),
        "galeri" to ("com.sec.android.gallery3d" to "แกลเลอรี"),
        "แกลเลอรี" to ("com.sec.android.gallery3d" to "แกลเลอรี"),
        "แกลลอรี่" to ("com.sec.android.gallery3d" to "แกลเลอรี"),
        "camera" to ("com.sec.android.app.camera" to "กล้อง"),
        "kamera" to ("com.sec.android.app.camera" to "กล้อง"),
        "กล้อง" to ("com.sec.android.app.camera" to "กล้อง"),
        "กล้องถ่ายรูป" to ("com.sec.android.app.camera" to "กล้อง"),
        "gmail" to ("com.google.android.gm" to "Gmail"),
        "email" to ("com.google.android.gm" to "Gmail"),
        "จีเมล" to ("com.google.android.gm" to "Gmail"),
        "อีเมล" to ("com.google.android.gm" to "Gmail"),
        "spotify" to ("com.spotify.music" to "Spotify"),
        "สปอติฟาย" to ("com.spotify.music" to "Spotify"),
        "instagram" to ("com.instagram.android" to "Instagram"),
        "ig" to ("com.instagram.android" to "Instagram"),
        "อินสตาแกรม" to ("com.instagram.android" to "Instagram"),
        "ไอจี" to ("com.instagram.android" to "Instagram"),
        "tiktok" to ("com.ss.android.ugc.trill" to "TikTok"),
        "tt" to ("com.ss.android.ugc.trill" to "TikTok"),
        "ติ๊กต็อก" to ("com.ss.android.ugc.trill" to "TikTok"),
        "ติกตอก" to ("com.ss.android.ugc.trill" to "TikTok"),
        "twitter" to ("com.twitter.android" to "X"),
        "x" to ("com.twitter.android" to "X"),
        "ทวิตเตอร์" to ("com.twitter.android" to "X"),
        "facebook" to ("com.facebook.katana" to "Facebook"),
        "fb" to ("com.facebook.katana" to "Facebook"),
        "เฟซบุ๊ก" to ("com.facebook.katana" to "Facebook"),
        "เฟสบุ๊ค" to ("com.facebook.katana" to "Facebook"),
        "telegram" to ("org.telegram.messenger" to "Telegram"),
        "เทเลแกรม" to ("org.telegram.messenger" to "Telegram"),
        "tokopedia" to ("com.tokopedia.tkpd" to "Tokopedia"),
        "tokped" to ("com.tokopedia.tkpd" to "Tokopedia"),
        "โทโคพีเดีย" to ("com.tokopedia.tkpd" to "Tokopedia"),
        "shopee" to ("com.shopee.id" to "Shopee"),
        "ช้อปปี้" to ("com.shopee.id" to "Shopee"),
        "gojek" to ("com.gojek.app" to "Gojek"),
        "โกเจ็ก" to ("com.gojek.app" to "Gojek"),
        "grab" to ("com.grabtaxi.passenger" to "Grab"),
        "แกร็บ" to ("com.grabtaxi.passenger" to "Grab"),
        "traveloka" to ("com.traveloka.android" to "Traveloka"),
        "ทราเวลโอก้า" to ("com.traveloka.android" to "Traveloka"),
        "netflix" to ("com.netflix.mediaclient" to "Netflix"),
        "เน็ตฟลิกซ์" to ("com.netflix.mediaclient" to "Netflix"),
        "play store" to ("com.android.vending" to "Play Store"),
        "playstore" to ("com.android.vending" to "Play Store"),
        "เพลย์สโตร์" to ("com.android.vending" to "Play Store"),
        "เพลย์สโตร์" to ("com.android.vending" to "Play Store"),
        "calculator" to ("com.sec.android.app.popupcalculator" to "เครื่องคิดเลข"),
        "kalkulator" to ("com.sec.android.app.popupcalculator" to "เครื่องคิดเลข"),
        "เครื่องคิดเลข" to ("com.sec.android.app.popupcalculator" to "เครื่องคิดเลข"),
        "phone" to ("com.samsung.android.dialer" to "โทรศัพท์"),
        "telepon" to ("com.samsung.android.dialer" to "โทรศัพท์"),
        "โทรศัพท์" to ("com.samsung.android.dialer" to "โทรศัพท์"),
        "contacts" to ("com.samsung.android.app.contacts" to "รายชื่อ"),
        "kontak" to ("com.samsung.android.app.contacts" to "รายชื่อ"),
        "รายชื่อ" to ("com.samsung.android.app.contacts" to "รายชื่อ"),
        "ผู้ติดต่อ" to ("com.samsung.android.app.contacts" to "รายชื่อ"),
        "messages" to ("com.google.android.apps.messaging" to "ข้อความ"),
        "pesan" to ("com.google.android.apps.messaging" to "ข้อความ"),
        "sms" to ("com.google.android.apps.messaging" to "ข้อความ"),
        "ข้อความ" to ("com.google.android.apps.messaging" to "ข้อความ"),
        "เมสเสจ" to ("com.google.android.apps.messaging" to "ข้อความ"),
        "my files" to ("com.sec.android.app.myfiles" to "ไฟล์ของฉัน"),
        "file saya" to ("com.sec.android.app.myfiles" to "ไฟล์ของฉัน"),
        "berkas" to ("com.sec.android.app.myfiles" to "ไฟล์ของฉัน"),
        "ไฟล์ของฉัน" to ("com.sec.android.app.myfiles" to "ไฟล์ของฉัน"),
        "ตัวจัดการไฟล์" to ("com.sec.android.app.myfiles" to "ไฟล์ของฉัน"),
        "perawatan perangkat" to ("com.samsung.android.lool" to "การดูแลอุปกรณ์"),
        "device care" to ("com.samsung.android.lool" to "การดูแลอุปกรณ์"),
        "การดูแลอุปกรณ์" to ("com.samsung.android.lool" to "การดูแลอุปกรณ์"),
        "samsung members" to ("com.samsung.android.voc" to "Samsung Members"),
        "rekam suara" to ("com.sec.android.app.voicenote" to "เครื่องบันทึกเสียง"),
        "voice recorder" to ("com.sec.android.app.voicenote" to "เครื่องบันทึกเสียง"),
        "เครื่องบันทึกเสียง" to ("com.sec.android.app.voicenote" to "เครื่องบันทึกเสียง"),
        "บันทึกเสียง" to ("com.sec.android.app.voicenote" to "เครื่องบันทึกเสียง")
    )

    private val safeClearInputRegex = Regex(
        "(clear\\s*(?:query|search|text|input|field|box)|" +
            "hapus\\s*(?:kueri|pencarian|penelusuran|teks|kolom|input|huruf|tulisan)|" +
            "backspace|bersihkan\\s*(?:pencarian|teks|kolom)|" +
            "(?:ลบ(?:คำค้นหา|คำค้น|ข้อความ|ช่อง|ตัวอักษร|สิ่งที่พิมพ์)|ล้าง(?:การค้นหา|ข้อความ|ช่อง|คำค้นหา)|ลบข้อความค้นหา))"
    )

    private fun isThaiChar(c: Char): Boolean = c.code in 0x0E00..0x0E7F

    private fun isThaiText(s: String): Boolean = s.any { isThaiChar(it) }

    private fun keywordMatches(text: String, kw: String): Boolean {
        return if (isThaiText(kw)) text.contains(kw)
        else Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(text)
    }

    private fun isOneOf(lower: String, vararg phrases: String): Boolean {
        if (phrases.any { lower == it }) return true
        val compact = lower.replace(Regex("\\s+"), "")
        return phrases.any { isThaiText(it) && compact == it.replace(Regex("\\s+"), "") }
    }

    private fun applyMeridiem(hour: Int, period: String): Int {
        return when (period.lowercase(Locale.ROOT)) {
            "siang", "เที่ยง" -> if (hour in 1..5) hour + 12 else hour
            "sore", "pm", "เย็น", "บ่าย" -> if (hour in 1..11) hour + 12 else hour
            "malam", "ค่ำ", "ดึก" -> when {
                hour == 12 -> 0
                hour in 1..11 -> hour + 12
                else -> hour
            }
            "pagi", "am", "เช้า" -> if (hour == 12) 0 else hour
            else -> hour
        }
    }

    private val safeClearViewIdRegex = Regex(
        "(search_close|search_clear|clear_btn|clear_button|clear_text|clear_query|delete_text|btn_clear)"
    )

    fun isSensitiveLabel(
        text: String,
        viewId: String = "",
        reason: String = "",
        isAggregatedCard: Boolean = false,
        isUnlabeled: Boolean = false,
        packageName: String = ""
    ): Boolean {
        val lower = text.lowercase(Locale.ROOT).trim()
        val lowerReason = reason.lowercase(Locale.ROOT).trim()
        val lowerId = viewId.substringAfterLast('/').lowercase(Locale.ROOT).trim()
        val lowerPkg = packageName.lowercase(Locale.ROOT)
        // Never block harmless search-bar clear ("X" / "Hapus kueri penelusuran"),
        // read-only order/filter buttons ("My Orders", "Bayar di Tempat", "Hapus Filter"),
        // or Calculator backspace ("Hapus" / "DEL")!
        if (safeClearInputRegex.containsMatchIn(lower) ||
            safeClearInputRegex.containsMatchIn(lowerReason) ||
            safeClearViewIdRegex.containsMatchIn(lowerId) ||
            nonTransactionalReadOnlyRegex.containsMatchIn(lower)
        ) {
            return false
        }
        if ((lowerPkg.contains("calculator") || lowerPkg.contains("kalkulator")) &&
            (lower == "hapus" || lower == "ลบ" || lower == "ล้าง" || lower == "c (hapus)" || lower.startsWith("c (") || lower == "del" || lower == "delete" ||
                lowerId.contains("del") || lowerId.contains("clear"))
        ) {
            return false
        }
        if (lowerPkg.contains("clock") &&
            (lower == "reset" || lower == "hapus" || lower == "รีเซ็ต" || lower == "ลบ" || lowerId.contains("reset") || lowerId.contains("stopwatch"))
        ) {
            return false
        }
        // CRITICAL: Never trigger HIGH_HARD_CONFIRM solely from aggregated multi-child card text
        // (e.g. Shopee product card "Ofero · Rp 5.2jt · Bayar di Tempat · Pre-Order", WA chat row
        // "Budi · Besok aku transfer ya", YouTube card "Cara Hapus Cache")!
        if (isAggregatedCard) {
            return lowerId.isNotBlank() && lowerId in sensitiveViewIds
        }
        if (lowerId.isNotBlank() && lowerId in sensitiveViewIds) {
            return true
        }
        val matchesLabel = sensitiveKeywords.any { kw ->
            keywordMatches(lower, kw)
        }
        if (matchesLabel) return true
        if (isUnlabeled && lowerReason.isNotBlank()) {
            return sensitiveKeywords.any { kw ->
                keywordMatches(lowerReason, kw)
            }
        }
        return false
    }

    /**
     * 2-Tier Smart Safety Classification:
     * - HIGH_HARD_CONFIRM: Financial / permanent destructive actions (Bayar, Transfer, Checkout, Hapus, Reset)
     *   -> ALWAYS requires explicit user tap/voice confirmation (NEVER auto-executes!).
     * - MEDIUM_COUNTDOWN: Outbound social/messaging submit buttons (Kirim, Send, Posting, Post, Tweet, Unggah, Cerita Anda)
     *   -> Shows a sleek 3-second Auto-Countdown Pill (hands-free auto-fires if user doesn't tap Cancel or Vol-Down!).
     * - NONE: Everyday navigation, reading, searching, playback, product/chat/video cards -> instant execution (<200ms).
     */
    fun classifyActionRisk(
        text: String,
        viewId: String = "",
        reason: String = "",
        isAggregatedCard: Boolean = false,
        isUnlabeled: Boolean = false,
        packageName: String = ""
    ): ActionRiskLevel {
        if (isSensitiveLabel(text, viewId, reason, isAggregatedCard, isUnlabeled, packageName)) {
            return ActionRiskLevel.HIGH_HARD_CONFIRM
        }
        val lower = text.lowercase(Locale.ROOT).trim()
        val lowerReason = reason.lowercase(Locale.ROOT).trim()
        val lowerId = viewId.substringAfterLast('/').lowercase(Locale.ROOT).trim()
        if (safeClearInputRegex.containsMatchIn(lower) ||
            safeClearInputRegex.containsMatchIn(lowerReason) ||
            safeClearViewIdRegex.containsMatchIn(lowerId) ||
            nonOutboundMediumRegex.containsMatchIn(lower) ||
            nonTransactionalReadOnlyRegex.containsMatchIn(lower)
        ) {
            return ActionRiskLevel.NONE
        }
        // Never trigger countdown on Instagram Home Story tray avatar ("Cerita Anda" to view/open camera)
        if ((lower.contains("cerita anda") || lower.contains("your story") || lower.contains("เรื่องราวของคุณ") || lower.contains("สตอรี่ของคุณ")) &&
            homeStoryTrayViewIdRegex.containsMatchIn(lowerId)
        ) {
            return ActionRiskLevel.NONE
        }
        val matchesMediumId = lowerId.isNotBlank() && lowerId in mediumCountdownViewIds
        if (isAggregatedCard) {
            return if (matchesMediumId) ActionRiskLevel.MEDIUM_COUNTDOWN else ActionRiskLevel.NONE
        }
        val matchesMediumLabel = mediumCountdownKeywords.any { kw ->
            keywordMatches(lower, kw)
        }
        // Catch unlabeled Send/Post icons when AI's own reason clearly says "Kirim pesan" / "Posting story"
        val matchesMediumReasonOnly = isUnlabeled && mediumCountdownKeywords.any { kw ->
            keywordMatches(lowerReason, kw)
        }
        return if (matchesMediumLabel || matchesMediumId || matchesMediumReasonOnly) {
            ActionRiskLevel.MEDIUM_COUNTDOWN
        } else {
            ActionRiskLevel.NONE
        }
    }

    /**
     * Evaluates a user command deterministically against native device controls, system intents,
     * and the current UI tree. Returns null when the request requires real AI reasoning.
     */
    fun tryMatch(
        rawCommand: String,
        currentNodes: List<UiNode>,
        mode: AgentMode
    ): FastPathMatch? {
        val cmd = rawCommand.trim()
        if (cmd.isEmpty()) return null
        val hasQuestionMark = cmd.contains('?')

        val lower = normalizeCommand(cmd)
        if (lower.isEmpty()) return null

        // Multi-step chained requests ("naikan volume lalu buka youtube") always go to the AI brain!
        if (hasMultiStepConjunction(lower)) return null

        // 0. Native Android Device & Hardware Controls + Instant Math/Conversion (Rp 0, <50ms!)
        if (mode == AgentMode.ACTION) {
            tryMatchDeviceControl(lower, cmd, hasQuestionMark)?.let { return it }
        }

        // Complex analytical / open-ended commands must go straight to the AI brain
        if (hasQuestionMark || looksComplexOrAnalytical(lower)) return null

        // 1. System Navigation Shortcuts
        when {
            isOneOf(lower, "kembali", "back", "balik", "go back", "ย้อนกลับ", "กลับ", "ย้อน", "กลับไป") ->
                return FastPathMatch(AgentAction.SystemKey(SystemKeyAction.BACK, "ย้อนกลับ"))

            isOneOf(lower, "home", "beranda", "layar utama", "ke home", "go home", "หน้าหลัก", "หน้าแรก", "ไปหน้าหลัก", "กลับหน้าหลัก", "โฮม") ->
                return FastPathMatch(AgentAction.SystemKey(SystemKeyAction.HOME, "ไปหน้าหลัก"))

            isOneOf(lower, "recent", "recents", "aplikasi terakhir", "multitask", "แอปล่าสุด", "แอพพลิเคชั่นล่าสุด", "รายการล่าสุด", "สลับแอป", "มัลติทาสก์") ->
                return FastPathMatch(AgentAction.SystemKey(SystemKeyAction.RECENTS, "แอปล่าสุด"))

            isOneOf(lower, "notifikasi", "notifications", "buka notifikasi", "panel notifikasi", "การแจ้งเตือน", "แจ้งเตือน", "เปิดการแจ้งเตือน", "แผงการแจ้งเตือน") ->
                return FastPathMatch(AgentAction.SystemKey(SystemKeyAction.NOTIFICATIONS, "เปิดการแจ้งเตือน"))

            isOneOf(lower, "scroll bawah", "scroll ke bawah", "gulir bawah", "gulir ke bawah", "geser bawah", "geser ke bawah", "scroll down", "bawah", "เลื่อนลง", "เลื่อนหน้าจอลง", "เลื่อนไปด้านล่าง", "สกรอลล์ลง", "เลื่อนดูด้านล่าง") ->
                return FastPathMatch(AgentAction.Swipe(SwipeDirection.DOWN, "เลื่อนลง"))

            isOneOf(lower, "scroll atas", "scroll ke atas", "gulir atas", "gulir ke atas", "geser atas", "geser ke atas", "scroll up", "atas", "เลื่อนขึ้น", "เลื่อนหน้าจอขึ้น", "เลื่อนไปด้านบน", "สกรอลล์ขึ้น", "เลื่อนดูด้านบน") ->
                return FastPathMatch(AgentAction.Swipe(SwipeDirection.UP, "เลื่อนขึ้น"))

            isOneOf(lower, "geser kanan", "geser ke kanan", "swipe right", "ปัดขวา", "ปัดไปทางขวา", "สไวป์ขวา") ->
                return FastPathMatch(AgentAction.Swipe(SwipeDirection.RIGHT, "ปัดไปทางขวา"))

            isOneOf(lower, "geser kiri", "geser ke kiri", "swipe left", "ปัดซ้าย", "ปัดไปทางซ้าย", "สไวป์ซ้าย") ->
                return FastPathMatch(AgentAction.Swipe(SwipeDirection.LEFT, "ปัดไปทางซ้าย"))

            isOneOf(lower, "zoom in", "perbesar", "perbesar layar", "perbesar foto", "perbesar peta", "zoom in lagi", "ซูมเข้า", "ขยาย", "ขยายภาพ", "ขยายหน้าจอ", "ซูมอิน", "ขยายแผนที่") ->
                return FastPathMatch(AgentAction.PinchZoom(zoomIn = true, label = "ซูมเข้า (2 นิ้ว)"))

            isOneOf(lower, "zoom out", "perkecil", "perkecil layar", "perkecil foto", "perkecil peta", "zoom out lagi", "ซูมออก", "ย่อ", "ย่อภาพ", "ย่อหน้าจอ", "ซูมเอาท์", "ย่อแผนที่") ->
                return FastPathMatch(AgentAction.PinchZoom(zoomIn = false, label = "ซูมออก (2 นิ้ว)"))
        }

        // 2. Deep Search & Navigation Intents (Maps, Navigation, YouTube, Spotify, Play Store, Google, Direct URL)
        val navRegex = Regex(
            "^(?:(?:arahkan|navigasi|rute|petunjuk\\s+arah|jalan|navigate|directions)\\s+(?:ke|to)\\s+|" +
                "(?:นำทาง(?:ไป|ไปที่|ไปยัง|สู่)?|หาเส้นทาง(?:ไป|ไปที่|ไปยัง|สู่)?|เส้นทาง(?:ไป|ไปที่|ไปยัง|สู่)?|พาไป(?:ที่|ยัง)?)\\s*)(.+)$"
        )
        navRegex.find(lower)?.let { m ->
            val dest = m.groupValues[1].trim()
            if (dest.isNotEmpty() && !dest.contains("pengaturan") && !dest.contains("home") && !dest.contains("ตั้งค่า") && !dest.contains("หน้าหลัก")) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.MAPS_NAVIGATION,
                        queryOrUri = dest,
                        label = "นำทางไป \"$dest\""
                    )
                )
            }
        }

        val mapsRegex = Regex(
            "^(?:(?:cari|search|find)\\s+(.+?)\\s+(?:di|on|in)\\s+(?:google\\s+)?(?:maps|peta)|" +
                "(?:ค้นหา|ค้น|หา)(.+?)(?:ใน|บน)(?:กูเกิล\\s*)?(?:แมพ|แผนที่))$"
        )
        mapsRegex.find(lower)?.let { m ->
            val query = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
            if (query.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.MAPS_SEARCH,
                        queryOrUri = query,
                        label = "ค้นหา \"$query\" ใน Google Maps"
                    )
                )
            }
        }

        // Only hijack pure "search" navigation; "putar/play/mainkan" goes to AI brain to actually play!
        val ytRegex = Regex(
            "^(?:(?:cari|search)\\s+(.+?)\\s+(?:di|on|in)\\s+(?:youtube|yt)|" +
                "(?:ค้นหา|ค้น|หา)(.+?)(?:ใน|บน)(?:ยูทูบ|ยูทูป|youtube|yt))$"
        )
        ytRegex.find(lower)?.let { m ->
            val query = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
            if (query.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.YOUTUBE_SEARCH,
                        queryOrUri = query,
                        label = "ค้นหา \"$query\" ใน YouTube"
                    )
                )
            }
        }

        val spotifySearchRegex = Regex(
            "^(?:(?:cari|search)\\s+(.+?)\\s+(?:di|on|in)\\s+spotify|" +
                "(?:ค้นหา|ค้น|หา)(.+?)(?:ใน|บน)(?:สปอติฟาย|spotify))$"
        )
        spotifySearchRegex.find(lower)?.let { m ->
            val query = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
            if (query.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.SPOTIFY_SEARCH,
                        queryOrUri = query,
                        label = "ค้นหา \"$query\" ใน Spotify"
                    )
                )
            }
        }

        val playStoreRegex = Regex(
            "^(?:(?:cari|search)\\s+(?:aplikasi\\s+|app\\s+)?(.+?)\\s+(?:di|on|in)\\s+(?:google\\s+)?play\\s*store|" +
                "(?:install|instal|download|unduh)\\s+(?:aplikasi\\s+|app\\s+)(.+)|" +
                "(?:ค้นหา|ค้น|หา)\\s*(?:แอป|แอพ|แอปพลิเคชัน)?\\s*(.+?)\\s*(?:ใน|บน)\\s*(?:กูเกิล\\s*)?(?:เพลย์\\s*สโตร์|play\\s*store)|" +
                "(?:ติดตั้ง|ดาวน์โหลด|โหลด)\\s*(?:แอป|แอพ|แอปพลิเคชัน)?\\s*(.+))$"
        )
        playStoreRegex.find(lower)?.let { m ->
            val appQuery = listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (appQuery.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.PLAY_STORE_SEARCH,
                        queryOrUri = appQuery,
                        label = "ค้นหา \"$appQuery\" ใน Play Store"
                    )
                )
            }
        }

        val googleSearchRegex = Regex(
            "^(?:(?:cari|search)\\s+(.+?)\\s+(?:di|on|in)\\s+google|" +
                "(?:googling|google|search google|cari di google)\\s+(.+)|" +
                "(?:ค้นหา|ค้น|หา)(.+?)(?:ใน|บน)(?:กูเกิล|google)|" +
                "(?:กูเกิล|ค้นในกูเกิล)\\s*(.+))$"
        )
        googleSearchRegex.find(lower)?.let { m ->
            val query = listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (query.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.WEB_SEARCH,
                        queryOrUri = query,
                        label = "ค้นหา \"$query\" ใน Google"
                    )
                )
            }
        }

        // Direct URL open ("buka openai.com" / "open https://...")
        val urlRegex = Regex("^(?:buka|open|เปิด)\\s+(https?://\\S+|[a-z0-9-]+\\.(?:com|id|org|net|ai|io|co\\.id)(?:/\\S*)?)$")
        urlRegex.find(lower)?.let { m ->
            val rawUrl = m.groupValues[1]
            val normalized = if (rawUrl.startsWith("http")) rawUrl else "https://$rawUrl"
            return FastPathMatch(
                AgentAction.LaunchDeepIntent(
                    intentKind = DeepIntentKind.WEB_URL,
                    queryOrUri = normalized,
                    label = "เปิด $rawUrl"
                )
            )
        }

        // 3. Direct App Launch & Settings Shortcuts (Indonesian + English)
        val settingsShortcuts = mapOf(
            "wifi" to "android.settings.WIFI_SETTINGS",
            "wi-fi" to "android.settings.WIFI_SETTINGS",
            "ไวไฟ" to "android.settings.WIFI_SETTINGS",
            "ไว-ไฟ" to "android.settings.WIFI_SETTINGS",
            "วายฟาย" to "android.settings.WIFI_SETTINGS",
            "bluetooth" to "android.settings.BLUETOOTH_SETTINGS",
            "บลูทูธ" to "android.settings.BLUETOOTH_SETTINGS",
            "display" to "android.settings.DISPLAY_SETTINGS",
            "tampilan" to "android.settings.DISPLAY_SETTINGS",
            "layar" to "android.settings.DISPLAY_SETTINGS",
            "screen timeout" to "android.settings.DISPLAY_SETTINGS",
            "การแสดงผล" to "android.settings.DISPLAY_SETTINGS",
            "หน้าจอ" to "android.settings.DISPLAY_SETTINGS",
            "baterai" to "android.settings.BATTERY_SAVER_SETTINGS",
            "battery" to "android.settings.BATTERY_SAVER_SETTINGS",
            "แบตเตอรี่" to "android.settings.BATTERY_SAVER_SETTINGS",
            "แบต" to "android.settings.BATTERY_SAVER_SETTINGS",
            "nfc" to "android.settings.NFC_SETTINGS",
            "เอ็นเอฟซี" to "android.settings.NFC_SETTINGS",
            "suara" to "android.settings.SOUND_SETTINGS",
            "sound" to "android.settings.SOUND_SETTINGS",
            "เสียง" to "android.settings.SOUND_SETTINGS",
            "pesawat" to "android.settings.AIRPLANE_MODE_SETTINGS",
            "airplane" to "android.settings.AIRPLANE_MODE_SETTINGS",
            "โหมดเครื่องบิน" to "android.settings.AIRPLANE_MODE_SETTINGS",
            "lokasi" to "android.settings.LOCATION_SOURCE_SETTINGS",
            "location" to "android.settings.LOCATION_SOURCE_SETTINGS",
            "ตำแหน่ง" to "android.settings.LOCATION_SOURCE_SETTINGS",
            "พิกัด" to "android.settings.LOCATION_SOURCE_SETTINGS"
        )
        if ((lower == "ตั้งค่า" || lower == "การตั้งค่า" || lower == "ตั้งเครื่อง") && mode == AgentMode.ACTION) {
            return FastPathMatch(AgentAction.OpenApp("com.android.settings", "ตั้งค่า"))
        }
        val settingsRegex = Regex(
            "^(?:(?:buka|open|tunjukkan|show|ke)\\s+(?:aplikasi\\s+|pengaturan\\s+|settings\\s+)?|" +
                "(?:เปิด(?:แอป|แอพ|โปรแกรม|การตั้งค่า|ตั้งค่า)?|ไปที่|แสดง)\\s*)(.+)$"
        )
        settingsRegex.find(lower)?.let { m ->
            val target = m.groupValues[1].trim()
            knownApps[target]?.let { (pkg, appLabel) ->
                if (mode == AgentMode.ACTION) {
                    return FastPathMatch(AgentAction.OpenApp(pkg, appLabel))
                }
            }
            val settingsIntent = lower.contains("pengaturan") || lower.contains("settings") || lower.contains("nfc") ||
                lower.contains("screen timeout") || lower.contains("ตั้งค่า") || lower.contains("ตั้งระบบ") ||
                target.contains("nfc") || target.contains("เอ็นเอฟซี")
            if (settingsIntent) {
                settingsShortcuts.entries.firstOrNull { target.contains(it.key) }?.let { (kw, actionStr) ->
                    if (mode == AgentMode.ACTION) {
                        return FastPathMatch(
                            AgentAction.LaunchDeepIntent(
                                intentKind = DeepIntentKind.SETTINGS_PAGE,
                                queryOrUri = actionStr,
                                label = "เปิดการตั้งค่า ($kw)"
                            )
                        )
                    }
                }
            }
        }

        // 4. Direct Typing into focused/visible EditText ("ketik Halo dunia" / "type hello")
        val typeRegex = Regex("^(?:(?:ketik|tulis|type|input)\\s+|(?:พิมพ์|เขียนข้อความ|พิมพ์ข้อความ)\\s*)(.+)$", RegexOption.IGNORE_CASE)
        typeRegex.find(cmd)?.let { m ->
            val textToType = m.groupValues[1].trim()
            val editableNode = currentNodes.firstOrNull { it.isEditable }
            if (textToType.isNotEmpty() && editableNode != null && mode == AgentMode.ACTION) {
                return FastPathMatch(
                    AgentAction.TypeText(
                        somId = editableNode.somId,
                        text = textToType,
                        submit = false,
                        label = "พิมพ์ \"$textToType\""
                    )
                )
            }
        }

        // 5. Direct On-Screen Element Matcher (Tap / Guide directly from Accessibility Tree)
        val tapRegex = Regex(
            "^(?:(?:klik|tekan|pilih|pencet|buka|tap|click|press|open|tunjukkan|show|mana|dimana)\\s+(?:tombol\\s+|menu\\s+|icon\\s+|ikon\\s+)?|" +
                "(?:แตะ|กด|คลิก|เลือก|เปิด|แสดง|อยู่ที่|อยู่ตรงไหน|ตรงไหน)\\s*(?:ปุ่ม|เมนู|ไอคอน|ไอค่อน)?\\s*)(.+)$"
        )
        tapRegex.find(lower)?.let { m ->
            val query = m.groupValues[1].trim()
            if (query.length >= 2) {
                val matchedNode = findBestUiNodeMatch(query, currentNodes)
                if (matchedNode != null) {
                    val guideIntent = mode == AgentMode.GUIDANCE || lower.startsWith("mana") || lower.startsWith("dimana") ||
                        lower.startsWith("tunjukkan") || lower.startsWith("อยู่ที่") || lower.startsWith("อยู่ตรงไหน") ||
                        lower.startsWith("ตรงไหน") || lower.startsWith("แสดง")
                    return if (guideIntent) {
                        FastPathMatch(
                            AgentAction.GuideHighlight(
                                somId = matchedNode.somId,
                                boundsNorm = matchedNode.boundsNorm,
                                instruction = "แตะ \"${matchedNode.displayLabel}\" ที่นี่"
                            )
                        )
                    } else {
                        val sensitive = isSensitiveLabel(matchedNode.displayLabel) || isSensitiveLabel(query)
                        FastPathMatch(
                            AgentAction.TapNode(
                                somId = matchedNode.somId,
                                label = "แตะ \"${matchedNode.displayLabel}\"",
                                isSensitive = sensitive
                            )
                        )
                    }
                }
            }
        }

        return null
    }

    private fun normalizeCommand(raw: String): String {
        var s = raw.lowercase(Locale.ROOT).trim().trimEnd('?', '!', '.')
        // Strip leading conversational fillers ("tolong bantu naikan volume" / "ช่วยเพิ่มเสียง")
        val leadRegex = Regex(
            "^(?:(?:tolong|coba|bisa|please|hey\\s+skydive|skydive|hei|hai|eh|bantu|yuk)[,\\s]+|" +
                "(?:กรุณา|ช่วย|ลอง|สกายไดรฟ์|สกาย|เฮ้|หวัดดี|ขอให้|อยากให้|ขอ)\\s*)"
        )
        while (leadRegex.containsMatchIn(s)) {
            s = s.replaceFirst(leadRegex, "").trim()
        }
        // Strip trailing polite particles ("naikan volume dong ya" / "เพิ่มเสียงหน่อยครับ")
        val trailRegex = Regex(
            "(?:[\\s,]+(?:dong|ya|yah|deh|nih|sih|aja|saja|please|sekarang|bentar|sebentar|ตอนนี้|เดี๋ยวนี้|เดี๋ยว|แป๊บ)|" +
                "(?:ครับ|ค่ะ|คะ|นะ|น่ะ|หน่อย|สิ|ซิ|จ้า|จ้ะ|ด้วย|เลย|ที))\\s*$"
        )
        while (trailRegex.containsMatchIn(s)) {
            s = s.replaceFirst(trailRegex, "").trim()
        }
        return s
    }

    private fun tryMatchDeviceControl(lower: String, rawOriginal: String, hasQuestionMark: Boolean): FastPathMatch? {
        // --- 0. Safe Direct Communication Composers (WhatsApp by Phone, SMS, Email, Share) ---
        // Check before the "kirim" guard so direct phone/email composers open pre-filled in <50ms!
        val waDirectRegex = Regex(
            "^(?:kirim\\s+(?:wa|whatsapp)|chat\\s+(?:wa|whatsapp))\\s+(?:ke\\s+)?([+\\d][\\d\\s-]{6,})(?:\\s+(?:bilang|isi|pesan|:)?\\s*(.+))?$"
        )
        val waDirectThaiRegex = Regex(
            "^(?:ส่ง(?:ข้อความ)?(?:หา|ไปที่|ไปยัง|ทาง)?(?:wa|whatsapp|วอทส์แอพ|วอทส์แอป|แชท)?|แชท(?:wa|whatsapp|วอทส์แอพ)?)\\s*([+\\d][\\d\\s-]{6,})(?:\\s*(?:ว่ามี|บอกว่า|ข้อความ|:|ว่า)\\s*(.+))?$"
        )
        (waDirectRegex.find(lower) ?: waDirectThaiRegex.find(lower))?.let { m ->
            val digits = normalizeIndonesianPhone(m.groupValues[1])
            val body = m.groupValues[2].trim()
            if (digits.length >= 9) {
                val url = if (body.isNotBlank()) {
                    "https://wa.me/$digits?text=${URLEncoder.encode(body, "UTF-8")}"
                } else {
                    "https://wa.me/$digits"
                }
                return FastPathMatch(
                    AgentAction.LaunchDeepIntent(
                        intentKind = DeepIntentKind.WHATSAPP_CHAT,
                        queryOrUri = url,
                        label = "เปิด WhatsApp ถึง $digits"
                    )
                )
            }
        }

        val smsDirectRegex = Regex(
            "^(?:kirim\\s+sms|sms)\\s+(?:ke\\s+)?([+\\d][\\d\\s-]{5,})(?:\\s+(?:bilang|isi|pesan|:)?\\s*(.+))?$"
        )
        val smsDirectThaiRegex = Regex(
            "^(?:ส่ง(?:ข้อความ)?(?:sms|เอสเอ็มเอส)(?:หา|ไปที่|ไปยัง)?|sms(?:หา|ไปที่)?)\\s*([+\\d][\\d\\s-]{5,})(?:\\s*(?:ว่ามี|บอกว่า|ข้อความ|:|ว่า)\\s*(.+))?$"
        )
        (smsDirectRegex.find(lower) ?: smsDirectThaiRegex.find(lower))?.let { m ->
            val phone = m.groupValues[1].filter { it.isDigit() || it == '+' }
            val body = m.groupValues[2].trim()
            if (phone.length >= 5) {
                return FastPathMatch(
                    AgentAction.DeviceControl(
                        kind = DeviceControlKind.SEND_SMS,
                        valueStr = "$phone|$body",
                        label = "ร่าง SMS ถึง $phone"
                    )
                )
            }
        }

        val emailDirectRegex = Regex(
            "^(?:kirim\\s+email|email)\\s+(?:ke\\s+)?([a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,})(?:\\s+(?:subjek|subject|tentang)\\s+(.+))?$"
        )
        val emailDirectThaiRegex = Regex(
            "^(?:ส่งอีเมล(?:หา|ไปที่|ไปยัง)?|อีเมล(?:หา|ไปที่|ไปยัง)?)\\s*([a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,})(?:\\s*(?:หัวข้อ|เรื่อง|subject)\\s*(.+))?$"
        )
        (emailDirectRegex.find(lower) ?: emailDirectThaiRegex.find(lower))?.let { m ->
            val to = m.groupValues[1].trim()
            val subject = m.groupValues[2].trim()
            return FastPathMatch(
                AgentAction.DeviceControl(
                    kind = DeviceControlKind.COMPOSE_EMAIL,
                    valueStr = "$to|$subject|",
                    label = "ร่างอีเมลถึง $to"
                )
            )
        }

        val shareRegex = Regex(
            "^(?:(?:bagikan|share)\\s+(?:teks\\s+)?|(?:แบ่งปัน|แชร์)\\s*(?:ข้อความ)?\\s*)(.+)$",
            RegexOption.IGNORE_CASE
        )
        if (lower.startsWith("bagikan teks ") || lower.startsWith("share teks ") ||
            lower.startsWith("แบ่งปันข้อความ") || lower.startsWith("แชร์ข้อความ") || lower.startsWith("แชร์ ")
        ) {
            shareRegex.find(rawOriginal.trim())?.let { m ->
                val payload = m.groupValues[1].trim()
                if (payload.isNotEmpty()) {
                    return FastPathMatch(
                        AgentAction.DeviceControl(DeviceControlKind.SHARE_TEXT, valueStr = payload, label = "แชร์ข้อความ")
                    )
                }
            }
        }

        // Never hijack app-specific content searches/playback/typing (e.g. "cari senter di tokopedia")
        val appContentMarkers = listOf(
            " di youtube", " di yt", " di spotify", " di tiktok", " di instagram", " di ig",
            " di tokopedia", " di shopee", " di maps", " di google", " di chrome", " di x",
            " di wa", " di whatsapp", " di play store", " di playstore",
            "ในยูทูบ", "ในยูทูป", "ในyt", "ในสปอติฟาย", "ในติ๊กต็อก", "ในติกตอก", "ในอินสตาแกรม", "ในไอจี",
            "ในโตโกพีเดีย", "ในช้อปปี้", "ในแผนที่", "ในกูเกิล", "ในโครม", "ในwa", "ในwhatsapp",
            "ในplay store", "ในplaystore"
        )
        if (appContentMarkers.any { lower.contains(it) }) return null
        if (Regex("^(?:(?:cari|search|putar|mainkan|play|posting|post|ketik|tulis|kirim|balas)\\s+|(?:ค้นหา|ค้น|หา|เล่น|เล่นเพลง|เปิดเพลง|โพสต์|พิมพ์|เขียน|ส่ง|ตอบ))").containsMatchIn(lower)) {
            return null
        }

        // --- A0. Instant Local Calculator & Unit Converter (Rp 0, <5ms!) ---
        QuickUtilityEngine.tryEvaluate(lower)?.let { calcResult ->
            return FastPathMatch(
                AgentAction.DeviceControl(
                    kind = DeviceControlKind.QUICK_CALCULATE,
                    valueStr = calcResult,
                    label = "ผลการคำนวณ"
                )
            )
        }

        // --- A. Instant Live Device Status Queries (Clock, Battery, Volume, Storage, Network) ---
        if (Regex(
                "^(?:(?:jam berapa|pukul berapa|sekarang jam berapa|tanggal berapa|hari apa|hari ini tanggal berapa|what time|what date|cek jam|cek tanggal).*|" +
                    "(?:ตอนนี้)?(?:กี่โมง(?:แล้ว)?|เวลาเท่าไหร่(?:แล้ว)?|ตอนนี้เวลาเท่าไหร่|วันนี้(?:วันที่)?เท่าไหร่|วันที่เท่าไหร่|วันนี้วันอะไร|วันอะไร|ดูเวลา(?:หน่อย)?|เช็คเวลา|เช็ควันที่|บอกเวลา|บอกวันที่))$"
            ).matches(lower) &&
            !lower.contains("buka") && !lower.contains("เปิด") && lower.length <= 42
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.GET_TIME_DATE, label = "เวลาและวันที่")
            )
        }
        if (Regex(
                "^(?:(?:baterai(?:\\s+tinggal|\\s+sisa)?\\s+berapa|berapa\\s+persen\\s+baterai|cek\\s+baterai|status\\s+baterai|sisa\\s+baterai|battery\\s*(?:level|status)?).*|" +
                    "(?:แบต(?:เตอรี่)?(?:เหลือ)?(?:เท่าไหร่|กี่เปอร์เซ็นต์|กี่เปอร์เซ็น|เท่าไร)|เช็คแบต(?:เตอรี่)?|สถานะแบต(?:เตอรี่)?|เปอร์เซ็นต์แบต(?:เตอรี่)?))$"
            ).matches(lower) &&
            lower.length <= 42
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.GET_BATTERY_STATUS, label = "สถานะแบตเตอรี่")
            )
        }
        if (Regex(
                "^(?:(?:volume\\s+berapa|berapa\\s+persen\\s+volume|cek\\s+volume|status\\s+volume).*|" +
                    "(?:เสียง(?:ดัง)?(?:เท่าไหร่|กี่เปอร์เซ็นต์|กี่เปอร์เซ็น)|ระดับเสียง(?:เท่าไหร่)?|เช็ค(?:ระดับ)?เสียง|สถานะเสียง))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.GET_VOLUME_STATUS, label = "สถานะเสียง")
            )
        }
        if (Regex(
                "^(?:(?:cek\\s+(?:penyimpanan|storage|memori)|sisa\\s+(?:penyimpanan|storage|memori)|(?:penyimpanan|storage|memori)\\s+(?:tinggal|sisa)\\s+berapa|status\\s+(?:penyimpanan|storage)).*|" +
                    "(?:เช็ค(?:พื้นที่จัดเก็บ|ที่เก็บข้อมูล|หน่วยความจำ|พื้นที่ว่าง)|พื้นที่(?:จัดเก็บ|ว่าง)(?:เหลือ)?(?:เท่าไหร่|กี่กิกะไบต์)?|เนื้อที่(?:ว่าง|เหลือ)?(?:เท่าไหร่)?|ความจุ(?:เหลือ)?(?:เท่าไหร่)?|สถานะ(?:พื้นที่จัดเก็บ|ที่เก็บข้อมูล)))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.GET_STORAGE_STATUS, label = "สถานะพื้นที่จัดเก็บ")
            )
        }
        if (Regex(
                "^(?:(?:cek\\s+(?:wi-?fi|jaringan|internet|koneksi)|status\\s+(?:wi-?fi|jaringan|internet|koneksi)|lagi\\s+pakai\\s+wi-?fi\\s+atau\\s+data).*|" +
                    "(?:เช็ค(?:ไวไฟ|wi-?fi|อินเทอร์เน็ต|เน็ต|เครือข่าย|การเชื่อมต่อ)|สถานะ(?:ไวไฟ|อินเทอร์เน็ต|เครือข่าย|การเชื่อมต่อ)|ตอนนี้ใช้(?:ไวไฟ|อินเทอร์เน็ต|ข้อมูล)|ใช้(?:ไวไฟ|เน็ต|ข้อมูล)อยู่(?:ไหม|หรือเปล่า)))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.GET_NETWORK_STATUS, label = "สถานะเครือข่าย")
            )
        }

        // Never let analytical questions ("Apakah buka m-banking harus matikan Skydive?", "ทำไมเสียงเครื่องเบา?")
        // accidentally trigger disableSelf/orb/volume controls!
        if (hasQuestionMark || looksComplexOrAnalytical(lower)) return null

        // --- A1. Instant Safe Mode m-Banking (officially pauses Accessibility via disableSelf()) ---
        if (Regex(
                "(?:\\b(?:mode\\s*(?:m[-\\s]?banking|banking|bank)|banking\\s*mode|jeda\\s*(?:aksesibilitas|skydive)|matikan\\s*aksesibilitas|mau\\s*(?:buka|akses|pakai)\\s*m[-\\s]?banking)\\b|" +
                    "(?:โหมด\\s*(?:m[-\\s]?banking|แบงก์กิ้ง|โมบายแบงก์กิ้ง|ธนาคาร)|โหมดปลอดภัย(?:สำหรับ)?ธนาคาร|หยุด(?:การทำงานของ)?(?:ระบบ)?เข้าถึง|หยุดสกายไดรฟ์|ปิด(?:การ)?เข้าถึง|จะเปิด(?:แอป)?(?:โมบายแบงก์กิ้ง|ธนาคาร|m[-\\s]?banking)|เปิดโหมดธนาคาร))"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.BANKING_MODE, label = "โหมด m-Banking (หยุดการเข้าถึงชั่วคราว)")
            )
        }

        // --- A2. Instant Orb Overlay Controls ("sembunyikan orb", "pindah orb ke kiri bawah") ---
        if (Regex(
                "(?:\\b(?:sembunyikan|hilangkan|tutup|umpetin|matikan|hide|dismiss)\\b.*\\b(?:orb|bola\\s*(?:sky\\w*|orb|melayang)|ikon\\s*sky\\w*|icon\\s*sky\\w*|bubble|overlay)\\b|" +
                    "(?:ซ่อน|ปิด|เอาออก|เก็บ|ซ่อนปุ่ม).*(?:ออร์บ|ปุ่มลอย|ไอคอนสกาย|บับเบิ้ล|ลูกบอลลอย|overlay)|" +
                    "(?:ซ่อน|ปิด)(?:สกาย|skydive|ออร์บ))"
            ).containsMatchIn(lower) ||
            Regex("^(?:(?:sembunyikan|hilangkan|tutup|hide)\\s+(?:sky|skydive|bola)|(?:ซ่อน|ปิด)\\s*(?:สกาย|ออร์บ|ลูกบอล))$").matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.HIDE_ORB, label = "ซ่อนออร์บ")
            )
        }
        val moveOrbRegex = Regex(
            "(?:\\b(?:pindah\\w*|geser\\w*|taruh|letakkan|move)\\b.*\\b(?:orb|bola\\s*(?:sky\\w*|orb|melayang)|ikon\\s*sky\\w*|icon\\s*sky\\w*)\\b(?:\\s*(?:ke|di|to))?\\s*(.*)|" +
                "^(?:ย้าย|เลื่อน|วาง|ลาก)(?:ออร์บ|ปุ่มลอย|ไอคอนสกาย|ลูกบอลลอย)(?:ไปที่|ไปยัง|ไป|ที่|ไว้ที่|ไว้)\\s*(.*))$"
        )
        moveOrbRegex.find(lower)?.let { m ->
            val targetPos = m.groupValues[1].ifBlank { m.groupValues[2] }.trim().ifBlank { lower }
            return FastPathMatch(
                AgentAction.DeviceControl(
                    kind = DeviceControlKind.MOVE_ORB,
                    valueStr = targetPos,
                    label = "ย้ายออร์บ"
                )
            )
        }

        // --- B. Volume & Ringer Controls ---
        val stream = extractAudioStream(lower)
        if (Regex("^(?:(?:buka\\s+)?(?:panel|slider)\\s+volume|(?:เปิด)?(?:แผง|แผงควบคุม|สไลเดอร์)(?:ระดับ)?เสียง)$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_VOLUME_PANEL, label = "เปิดแผงเสียง")
            )
        }

        // Explicit percentage / max / half / zero volume
        if (Regex(
                "(?:(?:volume|suara|audio|sound)\\s*(?:nya)?\\s*(?:media|dering|ring|alarm|telepon)?\\s*(?:maksimal|maks|max|penuh|full|mentok|100\\s*%?)|" +
                    "(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)(?:มีเดีย|ริงโทน|อัลลาร์ม|ปลุก|โทรศัพท์|แจ้งเตือน)?\\s*(?:สูงสุด|แม็กซ์|เต็มที่|เต็ม|100\\s*%?))"
            ).containsMatchIn(lower) ||
            Regex("(?:(?:maksimal(?:kan|in)?|full(?:kan|in)?|penuh(?:kan|in)?)\\s+(?:volume|suara)|(?:เพิ่ม|ตั้ง|เร่ง)(?:ระดับ)?(?:เสียง|วอลุ่ม)(?:ให้)?(?:สูงสุด|เต็มที่|เต็ม|แม็กซ์))").containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_SET, valueInt = 100, valueStr = stream, label = "เสียง 100%")
            )
        }
        if (Regex(
                "(?:(?:volume|suara)\\s*(?:media|dering|alarm)?\\s*(?:setengah|separuh|50\\s*%)|" +
                    "(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)(?:มีเดีย|ริงโทน|อัลลาร์ม)?\\s*(?:ครึ่ง|ครึ่งหนึ่ง|50\\s*%))"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_SET, valueInt = 50, valueStr = stream, label = "เสียง 50%")
            )
        }
        // "atur volume 70%" / "naikkan volume ke 80%" / "volume 30 persen"
        val volSetRegex = Regex(
            "(?:(?:(?:atur|set|setel|ubah|buat|jadikan|naik(?:kan|an|in)?|turun(?:kan|in)?)\\s+)?(?:volume|suara)(?:\\s+(?:media|dering|ring|alarm|telepon|notif\\w*))?\\s*(?:ke|jadi|di|=)?|" +
                "(?:ตั้ง|ปรับ|เปลี่ยน|เพิ่ม|ลด|เร่ง)?(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)(?:มีเดีย|ริงโทน|อัลลาร์ม|โทรศัพท์|แจ้งเตือน)?(?:เป็น|ที่|ไปที่|=)?)\\s*(\\d{1,3})\\s*(%|persen|percent|เปอร์เซ็นต์|เปอร์เซ็น|เปอร์เซนต์|เปอร์เซน)?"
        )
        volSetRegex.find(lower)?.let { m ->
            val num = m.groupValues[1].toIntOrNull()
            val hasPctUnit = m.groupValues[2].isNotBlank()
            val hasTargetPrep = lower.contains(" ke ") || lower.contains(" jadi ") || lower.contains(" di ") || lower.contains("เป็น")
            if (num != null && (hasPctUnit || hasTargetPrep || num == 0 || num >= 10)) {
                return FastPathMatch(
                    AgentAction.DeviceControl(
                        kind = DeviceControlKind.VOLUME_SET,
                        valueInt = num.coerceIn(0, 100),
                        valueStr = stream,
                        label = "ตั้งเสียง ${num.coerceIn(0, 100)}%"
                    )
                )
            }
        }

        // Mute / Unmute
        if (lower in setOf(
                "mute", "bisukan", "bisukan suara", "matikan suara", "matiin suara", "matikan volume", "matiin volume", "senyapkan suara", "mute volume", "mute sound",
                "ปิดเสียง", "ปิดเสียงทั้งหมด", "เงียบเสียง", "ปิดวอลุ่ม", "ปิดระดับเสียง"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_MUTE, valueStr = stream, label = "ปิดเสียง")
            )
        }
        if (lower in setOf(
                "unmute", "nyalakan suara", "nyalain suara", "hidupkan suara", "aktifkan suara", "unmute volume", "unmute sound",
                "เปิดเสียง", "ปลดปิดเสียง", "ยกเลิกปิดเสียง", "เปิดเสียงอีกครั้ง", "เปิดวอลุ่ม", "เปิดระดับเสียง"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_UNMUTE, valueStr = stream, label = "เปิดเสียง")
            )
        }

        // Ringer mode (Silent / Vibrate / Normal)
        if (Regex("^(?:(?:aktifkan\\s+|ubah\\s+ke\\s+|ke\\s+)?(?:mode\\s+senyap|mode\\s+hening|mode\\s+silent|silent\\s+mode)|(?:เปิด|เปลี่ยนเป็น|เข้า)?(?:โหมด)?(?:เงียบ|ปิดเสียง|ไซเลนต์|silent)(?:โหมด)?)$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.RINGER_SILENT, label = "โหมดเงียบ")
            )
        }
        if (Regex("^(?:(?:aktifkan\\s+|ubah\\s+ke\\s+|ke\\s+)?(?:mode\\s+getar|mode\\s+vibrate|vibrate\\s+mode|aktifkan\\s+getar)|(?:เปิด|เปลี่ยนเป็น|เข้า)?(?:โหมด(?:สั่น|ไวเบรต|vibrate)|สั่น|ไวเบรต)(?:โหมด)?)$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.RINGER_VIBRATE, label = "โหมดสั่น")
            )
        }
        if (Regex("^(?:(?:aktifkan\\s+|ubah\\s+ke\\s+|ke\\s+)?(?:mode\\s+dering|mode\\s+normal|aktifkan\\s+dering)|(?:เปิด|เปลี่ยนเป็น|เข้า)?(?:โหมด)?(?:เสียงดังปกติ|เสียงปกติ|ปกติ|ริงโทน|มีเสียง|normal)(?:โหมด)?)$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.RINGER_NORMAL, label = "โหมดเสียงปกติ")
            )
        }

        // Volume UP (handles typos & slang & Thai: เพิ่มเสียง, เร่งเสียง, เสียงดังขึ้น)
        val volUpRegex = Regex(
            "(?:(?:naik(?:kan|an|in)?|besar(?:kan|in)?|gede(?:kan|in)?|keras(?:kan|in)?|kencang(?:kan|in)?|kenceng(?:kan|in)?|tambah(?:kan|in)?|tingkat(?:kan|in)?|turn up|raise|increase|boost).*?(?:volume|suara|audio|sound)|" +
                "(?:volume|suara|audio|sound).*?(?:naik|up|keras|kencang|kenceng|besar|gede|tambah|plus|\\+)|" +
                "(?:เพิ่ม|เร่ง|เพิ่มระดับ|เร่งระดับ)(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)|" +
                "(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)(?:ดังขึ้น|เพิ่มขึ้น|ดัง|มากขึ้น|ขึ้น))"
        )
        if (volUpRegex.containsMatchIn(lower) && !lower.contains("kecil") && !lower.contains("turun") && !lower.contains("pelan") &&
            !lower.contains("ลด") && !lower.contains("เบา") && !lower.contains("ค่อย")
        ) {
            val steps = extractStepCount(lower)
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_UP, valueInt = steps, valueStr = stream, label = "เพิ่มเสียง")
            )
        }

        // Volume DOWN (turunkan, turunin, kecilkan, kecilin, pelankan, pelanin, kurangi / ลดเสียง, เสียงเบาลง)
        val volDownRegex = Regex(
            "(?:(?:turun(?:kan|in)?|kecil(?:kan|in)?|pelan(?:kan|in)?|kurang(?:i|in)?|rendah(?:kan|in)?|turn down|lower|decrease|reduce).*?(?:volume|suara|audio|sound)|" +
                "(?:volume|suara|audio|sound).*?(?:turun|down|kecil|pelan|rendah|kurang|minus|-)|" +
                "(?:ลด|ลดระดับ|ลดลง|เบาลง|เบา)(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)|" +
                "(?:ระดับ)?(?:เสียง|วอลุ่ม|โวลุ่ม)(?:ลดลง|เบาลง|ค่อยลง|เบา|ลด))"
        )
        if (volDownRegex.containsMatchIn(lower)) {
            val steps = extractStepCount(lower)
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.VOLUME_DOWN, valueInt = steps, valueStr = stream, label = "ลดเสียง")
            )
        }

        // --- C. Media Playback Controls ---
        if (Regex(
                "^(?:(?:lagu\\s+berikutnya|lagu\\s+selanjutnya|musik\\s+berikutnya|skip\\s+(?:lagu|musik|track)|ganti\\s+lagu|lewati\\s+lagu|next\\s+(?:song|track|music)|next)|" +
                    "(?:เล่น)?(?:เพลง)?(?:ถัดไป|ต่อไป|ข้ามเพลง|เปลี่ยนเพลง|เพลงหน้า|เพลงถัดไป))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.MEDIA_NEXT, label = "เพลงถัดไป")
            )
        }
        if (Regex(
                "^(?:(?:lagu\\s+sebelumnya|musik\\s+sebelumnya|previous\\s+(?:song|track|music)|prev\\s+(?:song|track)|ulang\\s+lagu)|" +
                    "(?:เล่น)?(?:เพลง)?(?:ก่อนหน้า|เพลงที่แล้ว|ย้อนเพลง|เพลงก่อน|ย้อนกลับเพลง|ก่อนหน้า))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.MEDIA_PREVIOUS, label = "เพลงก่อนหน้า")
            )
        }
        if (Regex(
                "^(?:(?:pause|jeda|pause\\s+(?:lagu|musik|video)|jeda\\s+(?:lagu|musik|video)|hentikan\\s+(?:lagu|musik)|stop\\s+(?:lagu|musik)|matikan\\s+(?:lagu|musik)|matiin\\s+(?:lagu|musik)|lanjutkan\\s+(?:lagu|musik)|resume\\s+(?:lagu|musik)|play\\s+pause)|" +
                    "(?:pause|พัก|หยุดชั่วคราว|หยุดเล่นชั่วคราว|เล่นต่อ|เล่นหรือหยุด|หยุดเพลงชั่วคราว|เล่นเพลงต่อ|พักการเล่น|เล่นเพลง|เล่นวิดีโอ|หยุด|เล่น))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.MEDIA_PLAY_PAUSE, label = "หยุด/เล่นสื่อชั่วคราว")
            )
        }

        // --- D. Flashlight / Senter ---
        if (Regex(
                "(?:(?:nyala(?:kan|in)?|hidup(?:kan|in)?|idup(?:kan|in)?|aktif(?:kan|in)?|buka|turn on|enable).*?(?:senter|flashlight|torch|lampu flash)|" +
                    "(?:senter|flashlight|torch)\\s+(?:nyala|hidup|on|aktif)|" +
                    "(?:เปิด|เปิดใช้งาน).*?(?:ไฟฉาย|ไฟแฟลช|แฟลช)|(?:ไฟฉาย|แฟลช)(?:เปิด|ติด|สว่าง))"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.TORCH_ON, label = "เปิดไฟฉาย")
            )
        }
        if (Regex(
                "(?:(?:mati(?:kan|in)?|tutup|nonaktif(?:kan|in)?|padam(?:kan|in)?|turn off|disable).*?(?:senter|flashlight|torch|lampu flash)|" +
                    "(?:senter|flashlight|torch)\\s+(?:mati|off)|" +
                    "(?:ปิด|ปิดใช้งาน|ดับ).*?(?:ไฟฉาย|ไฟแฟลช|แฟลช)|(?:ไฟฉาย|แฟลช)(?:ปิด|ดับ|ออฟ|off))"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.TORCH_OFF, label = "ปิดไฟฉาย")
            )
        }
        if (lower in setOf("senter", "flashlight", "torch", "toggle senter", "lampu senter", "ไฟฉาย", "เปิดปิดไฟฉาย", "สวิตช์ไฟฉาย", "toggle ไฟฉาย")) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.TORCH_TOGGLE, label = "สลับไฟฉาย")
            )
        }

        // --- E. Screenshot, Lock Screen, Split Screen, Quick Settings, Power Dialog, Auto-Rotate ---
        if (Regex(
                "^(?:(?:ambil\\s+|take\\s+)?(?:screenshot|ss|ss\\s+layar|tangkap\\s+layar|capture\\s+screen|foto\\s+layar)|" +
                    "(?:จับภาพ(?:หน้าจอ)?|สกรีนช็อต|สกรีนช็อท|แคปหน้าจอ|แคปเจอร์หน้าจอ|ถ่ายภาพหน้าจอ|บันทึกภาพหน้าจอ|เซฟหน้าจอ|ถ่ายสกรีนช็อต))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.TAKE_SCREENSHOT, label = "จับภาพหน้าจอ")
            )
        }
        if (Regex(
                "^(?:(?:kunci\\s+layar|matikan\\s+layar|matiin\\s+layar|lock\\s+screen|kunci\\s+hp|tidurkan\\s+hp)|" +
                    "(?:ล็อกหน้าจอ|ล็อคหน้าจอ|ปิดหน้าจอ|ล็อคเครื่อง|ล็อกเครื่อง|ทำให้หน้าจอดับ|ดับหน้าจอ))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.LOCK_SCREEN, label = "ล็อกหน้าจอ")
            )
        }
        if (Regex(
                "^(?:(?:buka\\s+|aktifkan\\s+|mode\\s+)?(?:split\\s+screen|layar\\s+belah|bagi\\s+layar)|" +
                    "(?:เปิด|เปิดใช้งาน|เข้า)?(?:โหมด)?(?:แยกหน้าจอ|แบ่งหน้าจอ|แยกจอ|แบ่งจอ|สปลิตสกรีน)(?:โหมด)?)$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.SPLIT_SCREEN, label = "โหมดแบ่งหน้าจอ")
            )
        }
        if (Regex(
                "^(?:(?:buka\\s+|turunkan\\s+)?(?:quick\\s+settings|panel\\s+cepat|kontrol\\s+cepat|panel\\s+atas)|" +
                    "(?:เปิด|เลื่อนลง)?(?:แผงควบคุมด่วน|แผงควบคุมเร็ว|การตั้งค่าด่วน|แผงแจ้งเตือนด้านบน|แผงควบคุม|แผงด้านบน))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.QUICK_SETTINGS, label = "เปิดแผงควบคุมด่วน")
            )
        }
        if (Regex(
                "^(?:(?:buka\\s+)?(?:menu\\s+power|menu\\s+daya|tombol\\s+power|power\\s+menu|matikan\\s+hp|restart\\s+hp|mulai\\s+ulang\\s+hp)|" +
                    "(?:เปิด|แสดง)?(?:เมนูเปิดปิดเครื่อง|เมนูพลังงาน|เมนูเพาเวอร์|ปุ่มเปิดปิดเครื่อง|เมนูปิดเครื่อง)|" +
                    "(?:ปิดเครื่อง|รีสตาร์ทเครื่อง|รีสตาร์ทโทรศัพท์|เริ่มต้นเครื่องใหม่))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.POWER_DIALOG, label = "เปิดเมนูพลังงาน")
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|aktif(?:kan|in)?|hidup(?:kan|in)?|enable)\\s+(?:rotasi\\s+otomatis|rotasi\\s+layar|auto\\s*rotate)|" +
                    "(?:เปิด|เปิดใช้งาน)(?:การ)?หมุน(?:หน้าจอ)?อัตโนมัติ)$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.ROTATION_ON, label = "เปิดการหมุนอัตโนมัติ")
            )
        }
        if (Regex(
                "^(?:(?:mati(?:kan|in)?|nonaktif(?:kan|in)?|kunci|disable|lock)\\s+(?:rotasi\\s+otomatis|rotasi\\s+layar|auto\\s*rotate)|" +
                    "(?:ปิด|ปิดใช้งาน|ล็อก|ล็อค)(?:การ)?หมุน(?:หน้าจอ)?อัตโนมัติ)$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.ROTATION_OFF, label = "ล็อกการหมุนหน้าจอ")
            )
        }

        // --- E2. Clipboard & Camera Direct Modes & Calendar Events ---
        if (lower in setOf(
                "baca clipboard", "isi clipboard", "cek clipboard", "lihat clipboard", "apa isi clipboard",
                "อ่านคลิปบอร์ด", "ดูคลิปบอร์ด", "เช็คคลิปบอร์ด", "ในคลิปบอร์ดมีอะไร", "คลิปบอร์ดมีอะไร"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.CLIPBOARD_READ, label = "อ่านคลิปบอร์ด")
            )
        }
        if (lower in setOf(
                "tempel", "paste", "tempel teks", "paste teks", "tempel clipboard",
                "วางข้อความ", "วางคลิปบอร์ด", "วางจากคลิปบอร์ด", "แปะ", "แปะข้อความ", "แปะคลิปบอร์ด"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.CLIPBOARD_PASTE, label = "วางคลิปบอร์ด")
            )
        }
        val copyRegex = Regex(
            "^(?:(?:(?:tolong|coba|bisa)\\s+)*(?:salin|copy)\\s+(?:teks\\s+)?|(?:คัดลอก|ก๊อป(?:ปี้)?)(?:ข้อความ)?\\s*)(.+)$",
            RegexOption.IGNORE_CASE
        )
        if ((lower.startsWith("salin ") || lower.startsWith("copy ") || lower.startsWith("คัดลอก") || lower.startsWith("ก๊อป") || lower.startsWith("กอป")) &&
            !lower.contains("layar") && !lower.contains("หน้าจอ")
        ) {
            copyRegex.find(rawOriginal.trim())?.let { m ->
                val txt = m.groupValues[1].trim()
                if (txt.isNotEmpty()) {
                    return FastPathMatch(
                        AgentAction.DeviceControl(DeviceControlKind.CLIPBOARD_COPY, valueStr = txt, label = "คัดลอกข้อความ")
                    )
                }
            }
        }

        if (lower in setOf(
                "ambil foto", "buka kamera foto", "jepret foto", "foto sekarang",
                "ถ่ายรูป", "ถ่ายภาพ", "เปิดกล้องถ่ายรูป", "ไปที่กล้องถ่ายรูป", "ถ่ายรูปเลย"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_CAMERA_PHOTO, label = "เปิดกล้องถ่ายรูป")
            )
        }
        if (lower in setOf(
                "rekam video", "buka kamera video", "ambil video", "mode video",
                "อัดวิดีโอ", "บันทึกวิดีโอ", "เปิดกล้องวิดีโอ", "โหมดวิดีโอ", "ถ่ายวิดีโอ"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_CAMERA_VIDEO, label = "เปิดกล้องโหมดวิดีโอ")
            )
        }
        if (lower in setOf(
                "foto selfie", "ambil selfie", "kamera depan", "buka kamera depan", "mode selfie",
                "เซลฟี่", "ถ่ายเซลฟี่", "กล้องหน้า", "เปิดกล้องหน้า", "โหมดเซลฟี่", "ถ่ายรูปเซลฟี่"
            )
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_CAMERA_SELFIE, label = "เปิดกล้องหน้า (เซลฟี)")
            )
        }

        val calRegex = Regex(
            "^(?:(?:buat|tambah(?:kan)?|catat)\\s+(?:jadwal|acara|event|agenda)\\s+|" +
                "(?:สร้าง|เพิ่ม|บันทึก|จด)\\s*(?:นัดหมาย|นัด|กิจกรรม|อีเวนต์|ตารางนัด)\\s*)(.+)$"
        )
        calRegex.find(lower)?.let { m ->
            val rawRest = m.groupValues[1].trim()
            val timeInCal = Regex(
                "(?:\\s+(?:jam|pukul)\\s+|\\s*(?:เวลา|ตอน|ที่เวลา)\\s*)(\\d{1,2})(?:[:.](\\d{2}))?(?:\\s*(?:นาฬิกา)?\\s*)?(pagi|siang|sore|malam|am|pm|เช้า|เที่ยง|บ่าย|เย็น|ค่ำ|ดึก)?$"
            ).find(rawRest)
            val title = if (timeInCal != null) rawRest.removeRange(timeInCal.range).trim() else rawRest
            var hr = timeInCal?.groupValues?.get(1)?.toIntOrNull()
            val min = timeInCal?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val period = timeInCal?.groupValues?.get(3).orEmpty()
            if (hr != null && hr in 0..23) {
                hr = applyMeridiem(hr, period)
            }
            if (title.isNotEmpty()) {
                return FastPathMatch(
                    AgentAction.DeviceControl(
                        kind = DeviceControlKind.CREATE_CALENDAR_EVENT,
                        valueInt = hr,
                        secondaryInt = min,
                        valueStr = title.replaceFirstChar { it.uppercase() },
                        label = "สร้างนัดหมาย \"$title\""
                    )
                )
            }
        }

        // --- F. Brightness Controls ---
        val brightSetRegex = Regex(
            "(?:(?:(?:atur|set|setel|ubah)\\s+)?(?:kecerahan|brightness)(?:\\s+layar)?|" +
                "(?:ตั้ง|ปรับ|เปลี่ยน)?(?:ความสว่าง|ความสว่างหน้าจอ|brightness)(?:หน้าจอ)?)\\s*(?:ke|jadi|di|=|เป็น|ที่)?\\s*(\\d{1,3})\\s*(?:%|persen|percent|เปอร์เซ็นต์|เปอร์เซ็น|เปอร์เซนต์)?"
        )
        brightSetRegex.find(lower)?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()
            if (pct != null) {
                return FastPathMatch(
                    AgentAction.DeviceControl(DeviceControlKind.BRIGHTNESS_SET, valueInt = pct.coerceIn(5, 100), label = "ความสว่าง ${pct.coerceIn(5, 100)}%")
                )
            }
        }
        if (Regex("(?:(?:kecerahan|brightness|layar|ความสว่าง|หน้าจอ).*?(?:maksimal|penuh|full|max|paling terang|สูงสุด|เต็มที่|เต็ม|แม็กซ์|สว่างสุด))").containsMatchIn(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.BRIGHTNESS_SET, valueInt = 100, label = "ความสว่าง 100%")
            )
        }
        if (Regex("(?:(?:kecerahan|brightness|layar|ความสว่าง|หน้าจอ).*?(?:minimum|min|paling redup|paling gelap|ต่ำสุด|มินิมัม|มืดสุด|เบาสุด))").containsMatchIn(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.BRIGHTNESS_SET, valueInt = 10, label = "ความสว่าง 10%")
            )
        }
        if (Regex(
                "(?:(?:terang(?:kan|in)?|cerah(?:kan|in)?|naik(?:kan|an|in)?|tambah(?:kan|in)?|increase|raise).*?(?:layar|kecerahan|brightness)|" +
                    "(?:kecerahan|brightness).*?(?:naik|up|terang)|" +
                    "(?:เพิ่ม|เร่ง)(?:ความสว่าง|แสงหน้าจอ)|(?:ความสว่าง|หน้าจอ)(?:สว่างขึ้น|เพิ่มขึ้น|สูงขึ้น)|ทำให้สว่างขึ้น|สว่างขึ้น|ปรับสว่างขึ้น)"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.BRIGHTNESS_UP, valueInt = 22, label = "เพิ่มความสว่างหน้าจอ")
            )
        }
        if (!lower.contains("mode gelap") && !lower.contains("dark mode") && !lower.contains("โหมดมืด") && !lower.contains("โหมดกลางคืน") &&
            Regex(
                "(?:(?:redup(?:kan|in)?|gelap(?:kan|in)?|turun(?:kan|in)?|kurang(?:i|in)?|lower|decrease|dim).*?(?:layar|kecerahan|brightness)|" +
                    "(?:kecerahan|brightness).*?(?:turun|down|redup)|" +
                    "(?:ลด|หรี่)(?:ความสว่าง|แสงหน้าจอ)|(?:ความสว่าง|หน้าจอ)(?:ลดลง|มืดลง|เบาลง)|ทำให้มืดลง|หรี่ลง|มืดลง)"
            ).containsMatchIn(lower)
        ) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.BRIGHTNESS_DOWN, valueInt = 22, label = "ลดความสว่างหน้าจอ")
            )
        }

        // --- G. Timer & Alarm (+ View Alarms/Timers) ---
        if (lower in setOf("lihat alarm", "daftar alarm", "cek alarm", "show alarms", "ดูลิสต์ปลุก", "ดูนาฬิกาปลุก", "รายการปลุก", "เช็คนาฬิกาปลุก", "เช็คปลุก", "แสดงนาฬิกาปลุก", "ดูการปลุก", "ดูรายการปลุก")) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.SHOW_ALARMS, label = "ดูรายการปลุก")
            )
        }
        if (lower in setOf("lihat timer", "daftar timer", "cek timer", "show timers", "ดูลิสต์ตัวจับเวลา", "ดูตัวจับเวลา", "รายการตัวจับเวลา", "เช็คตัวจับเวลา", "แสดงตัวจับเวลา", "ดูไทเมอร์", "เช็คไทเมอร์", "ดูรายการตัวจับเวลา")) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.SHOW_TIMERS, label = "ดูรายการตัวจับเวลา")
            )
        }
        val timerRegex = Regex(
            "(?:(?:pasang|set|setel|atur|mulai|buat|nyala(?:kan|in)?)?\\s*timer\\s+(?:selama\\s+|untuk\\s+)?|" +
                "(?:ตั้ง|เริ่ม|เปิด|สร้าง)?\\s*(?:ตัวจับเวลา|ไทเมอร์|จับเวลา|timer|เวลา)?\\s*)(\\d+)\\s*(detik|second|seconds|menit|minute|minutes|jam|hour|hours|วินาที|วิ|นาที|ชั่วโมง|ชม\\.?)"
        )
        timerRegex.find(lower)?.let { m ->
            val amt = m.groupValues[1].toIntOrNull() ?: return@let
            val unit = m.groupValues[2]
            val seconds = when {
                unit.startsWith("jam") || unit.startsWith("hour") || unit.startsWith("ชั่วโมง") || unit.startsWith("ชม") -> amt * 3600
                unit.startsWith("menit") || unit.startsWith("minute") || unit.startsWith("นาที") -> amt * 60
                else -> amt
            }
            if (seconds in 1..86400) {
                return FastPathMatch(
                    AgentAction.DeviceControl(DeviceControlKind.SET_TIMER, valueInt = seconds, label = "ตั้งตัวจับเวลา $amt $unit")
                )
            }
        }

        if ((lower.contains("alarm") || lower.contains("bangunkan") || lower.contains("bangunin") || lower.contains("ปลุก")) &&
            !Regex("(?:\\b(?:hapus|matikan|matiin|batalkan|batal|nonaktif\\w*|delete|cancel|remove|off)\\b|(?:ลบ|ปิด|ยกเลิก|ล้าง|เอาออก))").containsMatchIn(lower)
        ) {
            val alarmRegex = Regex("(?:jam|pukul|at|เวลา|ตอน)?\\s*(\\d{1,2})(?:[:.](\\d{2}))?\\s*(?:นาฬิกา|โมง)?\\s*(pagi|siang|sore|malam|am|pm|เช้า|เที่ยง|บ่าย|เย็น|ค่ำ|ดึก)?")
            val match = alarmRegex.findAll(lower).firstOrNull { it.groupValues[1].isNotBlank() && (it.groupValues[1].toIntOrNull() ?: -1) in 0..23 }
            if (match != null) {
                var hour = match.groupValues[1].toIntOrNull() ?: -1
                val minute = match.groupValues[2].toIntOrNull() ?: 0
                val period = match.groupValues[3]
                if (hour in 0..23 && minute in 0..59) {
                    hour = applyMeridiem(hour, period)
                    val hh = hour.toString().padStart(2, '0')
                    val mm = minute.toString().padStart(2, '0')
                    return FastPathMatch(
                        AgentAction.DeviceControl(
                            kind = DeviceControlKind.SET_ALARM,
                            valueInt = hour,
                            secondaryInt = minute,
                            label = "ตั้งปลุก $hh:$mm"
                        )
                    )
                }
            }
        }

        // --- H. Wi-Fi / Bluetooth / NFC Panels & Smart Toggle Hybrid Handoff ---
        if (Regex("^(?:(?:buka\\s+)?(?:panel\\s+)?(?:wi-?fi|internet)|(?:เปิด)?(?:แผง(?:ควบคุม)?)(?:ไวไฟ|ไว-ไฟ|วายฟาย|อินเทอร์เน็ต|เน็ต)|(?:ไวไฟ|ไว-ไฟ|วายฟาย|อินเทอร์เน็ต|เน็ต))$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_WIFI_PANEL, label = "เปิดแผง Wi-Fi")
            )
        }
        if (Regex("^(?:(?:buka\\s+)?panel\\s+nfc|(?:เปิด)?(?:แผง(?:ควบคุม)?)?(?:nfc|เอ็นเอฟซี))$").matches(lower)) {
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.OPEN_NFC_PANEL, label = "เปิดแผง NFC")
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|hidup(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|turn on|turn off)\\s+(?:wi-?fi|internet)|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน)\\s*(?:ไวไฟ|ไว-ไฟ|วายฟาย|อินเทอร์เน็ต|wi-?fi|internet))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_WIFI_PANEL, label = "เปิดแผง Wi-Fi"),
                shouldContinueToCloudAfter = true
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|hidup(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|turn on|turn off)\\s+bluetooth|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน)\\s*(?:บลูทูธ|bluetooth))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_BLUETOOTH_SETTINGS, label = "เปิดการตั้งค่า Bluetooth"),
                shouldContinueToCloudAfter = true
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|ubah\\s+ke)?\\s*(?:mode\\s+gelap|dark\\s+mode|mode\\s+terang|light\\s+mode)(?:\\s+layar)?|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน|เปลี่ยนเป็น)?\\s*(?:โหมดมืด|โหมดกลางคืน|โหมดสว่าง|โหมดกลางวัน|dark\\s+mode|light\\s+mode)(?:\\s*หน้าจอ)?)$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_DISPLAY_SETTINGS, label = "เปิดการตั้งค่าการแสดงผล"),
                shouldContinueToCloudAfter = true
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|turn on|turn off)\\s+(?:mode\\s+pesawat|airplane\\s+mode)|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน)?\\s*(?:โหมดเครื่องบิน|โหมดบิน|airplane\\s+mode))$"
            ).matches(lower)
        ) {
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_AIRPLANE_SETTINGS, label = "เปิดการตั้งค่าโหมดเครื่องบิน"),
                shouldContinueToCloudAfter = true
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|buka)\\s+hotspot|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน|เปิดหน้า)?\\s*(?:ฮอตสปอต|แชร์อินเทอร์เน็ต|แชร์เน็ต|hotspot))$"
            ).matches(lower)
        ) {
            val isToggle = !lower.startsWith("buka ") && !lower.contains("ตั้งค่า") && !lower.startsWith("เปิดหน้า")
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_HOTSPOT_SETTINGS, label = "เปิดการตั้งค่าฮอตสปอต"),
                shouldContinueToCloudAfter = isToggle
            )
        }
        if (Regex(
                "^(?:(?:nyala(?:kan|in)?|aktif(?:kan|in)?|mati(?:kan|in)?|nonaktif(?:kan|in)?|buka)?\\s*(?:mode\\s+)?(?:jangan\\s+ganggu|do\\s+not\\s+disturb|dnd)|" +
                    "(?:เปิด|เปิดใช้งาน|ปิด|ปิดใช้งาน)?\\s*(?:โหมด)?(?:ห้ามรบกวน|ไม่รบกวน|ห้ามกวน|do\\s+not\\s+disturb|dnd))$"
            ).matches(lower)
        ) {
            val isToggle = !lower.startsWith("buka ") && !lower.contains("ตั้งค่า")
            return FastPathMatch(
                action = AgentAction.DeviceControl(DeviceControlKind.OPEN_DND_SETTINGS, label = "เปิดการตั้งค่าห้ามรบกวน"),
                shouldContinueToCloudAfter = isToggle
            )
        }

        // --- I. Safe Dialer Pre-fill ("telepon 08123456789") ---
        val dialRegex = Regex(
            "^(?:(?:telepon|telpon|telfon|hubungi|call|dial)\\s+|(?:โทร(?:หา|ไปที่)?|โทรศัพท์หา|กดโทร|dial)\\s*)([+\\d][\\d\\s-]{5,})$"
        )
        dialRegex.find(lower)?.let { m ->
            val num = m.groupValues[1].trim()
            return FastPathMatch(
                AgentAction.DeviceControl(DeviceControlKind.DIAL_NUMBER, valueStr = num, label = "โทร $num")
            )
        }

        return null
    }

    private fun normalizeIndonesianPhone(raw: String): String {
        val clean = raw.filter { it.isDigit() }
        return when {
            clean.startsWith("0") -> "66" + clean.drop(1)
            clean.startsWith("66") -> clean
            clean.startsWith("62") -> clean
            else -> clean
        }
    }

    private fun extractAudioStream(lower: String): String {
        return when {
            lower.contains("dering") || lower.contains("ring") || lower.contains("nada") ||
                lower.contains("ริงโทน") || lower.contains("เสียงเรียกเข้า") || lower.contains("เรียกเข้า") -> "ring"
            lower.contains("alarm") || lower.contains("อัลลาร์ม") || lower.contains("เสียงปลุก") || lower.contains("ปลุก") -> "alarm"
            lower.contains("telepon") || lower.contains("call") || lower.contains("โทร") || lower.contains("สนทนา") -> "call"
            lower.contains("notif") || lower.contains("แจ้งเตือน") -> "notification"
            else -> "media"
        }
    }

    private fun extractStepCount(lower: String): Int {
        val explicit = Regex("\\b([1-6])\\s*(?:tingkat|kali|step|level|bar|ระดับ|ขั้น|สเต็ป|ครั้ง)?").find(lower)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            explicit != null -> explicit
            lower.contains("dikit") || lower.contains("sedikit") || lower.contains("pelan-pelan") ||
                lower.contains("นิดหน่อย") || lower.contains("นิดเดียว") || lower.contains("ค่อยๆ") || lower.contains("เบาๆ") -> 1
            lower.contains("banyak") || lower.contains("jauh") || lower.contains("banget") ||
                lower.contains("เยอะ") || lower.contains("มาก") || lower.contains("สุด") || lower.contains("เต็มที่") -> 4
            else -> 2
        }
    }

    private fun hasMultiStepConjunction(lower: String): Boolean {
        val chainMarkers = listOf(
            " lalu ", " kemudian ", " terus ", " trus ", " sambil ", " setelah itu ", " habis itu ",
            " and then ", " then ",
            "จากนั้น", "หลังจากนั้น", "เสร็จแล้ว", "แล้วค่อย", "พร้อมกัน"
        )
        if (chainMarkers.any { lower.contains(it) }) return true
        return Regex(
            "(?:\\bdan\\s+(?:buka|cari|ketik|tulis|kirim|balas|putar|mainkan|play|scroll|geser|pilih|klik|ketuk|pencet|nyalakan|matikan|naikkan|turunkan|atur)\\b|" +
                "(?:แล้ว|และ)(?:เปิด|ค้นหา|หา|พิมพ์|เขียน|ส่ง|ตอบ|เล่น|เลื่อน|ปัด|เลือก|คลิก|แตะ|กด|ปิด|เพิ่ม|ลด|ตั้ง|โทร))"
        ).containsMatchIn(lower)
    }

    private val complexWordRegex = Regex(
        "(?:\\b(?:compare|bandingkan|rangkum|summarize|jelaskan|explain|rekomendasi|recommend|" +
            "termurah|cheapest|terbaik|best|kenapa|mengapa|apakah|berapa|apa\\s+itu|what|which|how|" +
            "buatkan|tolong\\s+cek|cari\\s+tahu|kirim\\s+pesan\\s+ke|balas)\\b|" +
            "(?:เปรียบเทียบ|เทียบราคา|เทียบสินค้า|สรุป|อธิบาย|แนะนำ|อยากรู้|ทำไม|อย่างไร|ยังไง|อะไรบ้าง|เท่าไหร่|เท่าไร|" +
            "อะไรคือ|คืออะไร|มีอะไรบ้าง|ตัวไหนดี|อันไหนดี|ดีที่สุด|ถูกที่สุด|แพงที่สุด|เร็วที่สุด|ช่วยเช็ค|ช่วยดู))"
    )

    private fun looksComplexOrAnalytical(lower: String): Boolean {
        return lower.length > 75 || complexWordRegex.containsMatchIn(lower) || lower.contains("?")
    }

    private fun findBestUiNodeMatch(query: String, nodes: List<UiNode>): UiNode? {
        val q = query.lowercase(Locale.ROOT).trim()
        var bestNode: UiNode? = null
        var bestScore = 0f

        for (node in nodes) {
            val candidates = listOf(node.text, node.contentDescription)
                .map { it.lowercase(Locale.ROOT).trim() }
                .filter { it.isNotEmpty() }
            if (candidates.isEmpty()) continue

            for (c in candidates) {
                val score = when {
                    c == q -> 1.0f
                    c.startsWith(q) && q.length >= 3 -> 0.88f
                    c.contains(q) && q.length >= 3 -> 0.78f
                    q.contains(c) && c.length >= 4 -> 0.72f
                    else -> 0f
                }
                val boosted = if (node.isClickable || node.isEditable) score + 0.08f else score
                if (boosted > bestScore) {
                    bestScore = boosted
                    bestNode = node
                }
            }
        }
        return if (bestScore >= 0.78f) bestNode else null
    }
}
