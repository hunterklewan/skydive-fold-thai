package com.skydive.fold.core.live

import java.util.Locale

/**
 * Controls Silent Action Mode for Skydive Live (Thai-first, with legacy Indonesian/English support):
 * - Pure UI / hardware action commands ("เลื่อนลง", "เปิด Instagram", "เพิ่มเสียง",
 *   "ย้อนกลับ", "แตะปุ่ม") execute cleanly WITHOUT redundant verbal confirmations.
 * - Verbal speech is ALWAYS preserved when the user asks a question, requests status/info,
 *   converses, or when an action fails / needs confirmation / clarification.
 */
object LiveSpeechPolicy {

    private val queryDeviceControls = setOf(
        "get_time",
        "get_battery",
        "get_volume",
        "get_storage",
        "get_network",
        "clipboard_read",
        "show_alarms",
        "show_timers"
    )

    private val pureActionTools = setOf(
        "tap_element",
        "tap_xy",
        "long_press_element",
        "long_press_xy",
        "double_tap",
        "drag_xy",
        "pinch_zoom",
        "run_action_batch",
        "type_text",
        "swipe_screen",
        "scroll_and_find",
        "open_app",
        "deep_action",
        "system_key",
        "save_working_note",
        "update_status_bubble",
        "recall_skill",
        "recall_memory",
        "wait_moment"
    )

    private val verbalExpectationPatterns = listOf(
        Regex("\\?"),
        Regex("\\b(apa|apakah|berapa|siapa|kapan|dimana|di\\s+mana|kenapa|mengapa|bagaimana|gimana|mana)\\b"),
        Regex("\\b(jelaskan|jelasin|ceritakan|ceritain|bacakan|bacain|baca|sebutkan|sebutin|kasih\\s+tahu|kasih\\s+tau|beri\\s+tahu|jawab|laporkan)\\b"),
        Regex("\\b(cek|mengecek|periksa|memeriksa|status|hitung|menghitung|bandingkan|membandingkan|rangkum|ringkas|ringkasan|laporan|audit|analisa|analisis|diagnosa|diagnostik|terjemahkan|artinya|maksudnya|info|lihat|melihat|liat|liatin|ukuran|kapasitas|persentase|kesehatan|harga|rekomendasi|saran|menurut\\s+kamu)\\b"),
        Regex("\\b(ada\\s+(?:\\S+\\s+){0,3}(?:gak|nggak|tidak|ga)|sudah\\s+belum|bisa\\s+(?:gak|nggak|ga))\\b"),
        // Thai question words + info/explain verbs (Thai has no word boundaries)
        Regex("(อะไร|ไหม|มั้ย|เท่าไหร่|เท่าไร|ใคร|เมื่อไหร่|ที่ไหน|ทำไม|อย่างไร|ยังไง|ไหน|หรือเปล่า|หรือ)"),
        Regex("(อธิบาย|บอก|อ่าน|สรุป|รายงาน|ตรวจ|เช็ค|ดู|ราคา|คำแนะนำ|ช่วยดู|เป็นยังไง|สถานะ)"),
        Regex("\\b(halo|hallo|hello|hai|hi|makasih|terima\\s+kasih|thanks|kabar|siapa\\s+kamu)\\b"),
        Regex("(สวัสดี|ขอบคุณ|เป็นไงบ้าง|ใครนะ)")
    )

    private val errorOrQuestionSignals = listOf(
        "SENSITIVE_CONFIRMATION_REQUIRED",
        "TARGET_MOVED_OFFSCREEN",
        "ACTION_INCOMPLETE:",
        "CONTINUE_CLOUD:",
        "tidak ditemukan",
        "tidak dikenal",
        "tidak tersedia",
        "gagal",
        "error",
        "izin",
        "belum aktif",
        "ไม่พบ",
        "ไม่รู้จัก",
        "ไม่พร้อม",
        "ล้มเหลว",
        "ผิดพลาด",
        "ไม่สำเร็จ",
        "ต้องยืนยัน",
        "ยังไม่เปิดใช้",
        "ไม่รองรับ",
        "ไม่ได้อนุญาต",
        "ไม่มีสิทธิ์"
    )

    private val importantModelSpeechPatterns = listOf(
        Regex("\\?"),
        Regex("\\b(maaf|gagal|tidak\\s+bisa|tidak\\s+ketemu|tidak\\s+ditemukan|konfirmasi|yakin|mau\\s+pilih|pilih\\s+yang\\s+mana|pilihan\\s+mana|mana\\s+yang|butuh)\\b"),
        Regex("\\b(izin\\s+(akses|mikrofon|kamera|penyimpanan|lokasi|aksesibilitas)|memerlukan\\s+izin|butuh\\s+izin)\\b"),
        // Thai equivalents: failure/apology/confirmation/choice/need
        Regex("(ไม่สามารถ|ล้มเหลว|ผิดพลาด|ไม่สำเร็จ|ขอโทษ|ยืนยัน|แน่ใจ|เลือกอันไหน|ต้องการให้|ต้องทำอย่างไร|ไม่เข้าใจ|กรุณา)"),
        // Thai permission prompts
        Regex("(อนุญาต|สิทธิ์|ไมโครโฟน|กล้อง|ตำแหน่งที่ตั้ง|การเข้าถึง|ต้องได้รับอนุญาต|เปิดใช้สิทธิ์)"),
        // Thai login/OTP/stock/offline/locked signals
        Regex("(เข้าสู่ระบบ|ล็อกอิน|รหัส\\s*OTP|OTP|แคปช่า|captcha|ยืนยันตัวตน|สินค้าหมด|หมดสต็อก|ออฟไลน์|การเชื่อมต่อ|ไม่พร้อมใช้งาน|ถูกล็อก|ยังไม่ได้เปิดใช้)"),
        Regex("\\b(login|masuk\\s+akun|otp|captcha|verifikasi|stok\\s+habis|habis|kosong|offline|koneksi|tidak\\s+tersedia|terkunci)\\b")
    )

    private val passiveUserInstructionChatterRegex = Regex(
        "\\b(?:selanjutnya\\s+)?silakan\\s+(?:pilih|ketuk|klik|tekan|geser|lanjutkan)\\b|(?:กรุณา|โปรด)\\s*(?:เลือก|แตะ|คลิก|กด|เลื่อน|ดำเนินการต่อ)"
    )

    data class StopListeningMatch(
        val snoozeMinutes: Int? = null,
        val matchedPhrase: String = "",
        val isAmbiguousSingleWord: Boolean = false
    )

    private val stopExclusionActionRegex = Regex(
        "\\b(cari|search|putar|play|mainkan|ketik|tulis|kirim|balas|lagu|musik|video|film|youtube|spotify|tokopedia|shopee|pesan|scroll|swipe|geser|buka|hapus)\\b|" +
            "(ค้นหา|เล่น|พิมพ์|ส่ง|ตอบ|เพลง|วิดีโอ|หนัง|ยูทูบ|เลื่อนหน้าจอ|ปัดหน้าจอ|ปัดซ้าย|ปัดขวา|ปัดขึ้น|ปัดลง|เปิดแอป|ปิดแอป|ซื้อสินค้า|สั่งซื้อ)" +
            "|(อย่า|ห้าม|ไม่ต้อง)\\s*(หยุด|เลิก)|\\b(jangan|don'?t|do\\s+not)\\s+(stop|berhenti)\\b"
    )

    private val stopListeningCommandPatterns = listOf(
        Regex("\\b(berhenti|stop|setop|udahan|cukup|matikan|tutup|nonaktifkan|jeda|pause)\\s+(?:dulu\\s+)?(mendengarkan|mendengar|dengar|dengerin|denger|merespons|merespon|mic|mikrofon|live|sesi|suara\\s+kamu)\\b"),
        Regex("\\b(jangan|stop|gak\\s+usah|nggak\\s+usah|tidak\\s+perlu|tak\\s+perlu)\\s+(dengar\\w*|denger\\w*|mendengar\\w*|merespon\\w*|bicara|ngomong)\\b"),
        Regex("\\b(sky|skydive|orb)\\s+(diam|diem|berhenti|stop|tidur|istirahat|matikan|tutup|selesai|cukup)\\b"),
        Regex("\\b(diam|diem|tidur|istirahat)\\s+(dulu|ya|sebentar|selama|sky|orb)\\b"),
        Regex("^(tutup\\s+sesi|matikan\\s+live|matikan\\s+sky|dadah|bye|bye\\s+sky|stop\\s+listening|go\\s+to\\s+sleep|mute\\s+yourself)[.!?,\\s]*$"),
        Regex("\\b(stop\\s+listening|pause\\s+listening|mute\\s+mic|turn\\s+off\\s+listening|go\\s+to\\s+sleep)\\b"),
        // Thai stop-listening commands: anchored whole short utterance so task content
        // ("เลื่อนหน้าจอจนพอแล้ว", "อย่าหยุดฟัง", etc.) never kills an active Live session.
        Regex("^(?:สกาย(?:น้อย|โฟลด์)?\\s*)?(?:หยุดฟัง|เลิกฟัง|หยุด|พอแล้ว|พอ|เงียบ|เงียบก่อน|ไปนอน|ปิดไมค์|ปิดไมโครโฟน|ปิดเสียง|ปิดสกาย(?:น้อย)?|ปิด\\s*live|ปิดเซสชัน|ไม่ต้องฟัง|หยุดได้แล้ว|หยุดก่อน|พักก่อน|พัก|สกายหยุด)(?:\\s*(?:สักครู่|แป๊บ|หน่อย|ก่อน|ได้แล้ว|นะ|น่ะ|ครับ|ค่ะ|คะ|เถอะ|เลย|แล้ว|ด้วย|\\d{1,3}\\s*(?:นาที|ชั่วโมง)))*[.!?,ฃๆ\\s]*$"),
        Regex("^(?:สกาย(?:น้อย|โฟลด์)?|sky|orb)\\s*(?:หยุด|เงียบ|นอน|ปิด|พัก|พอ)(?:\\s*(?:สักครู่|แป๊บ|หน่อย|ก่อน|ได้แล้ว|นะ|ครับ|ค่ะ|คะ|\\d{1,3}\\s*(?:นาที|ชั่วโมง)))*[.!?,ฃๆ\\s]*$")
    )

    private val cancelTaskCommandPatterns = listOf(
        Regex("^(stop|setop|berhenti|batal|batalkan|cancel|jangan|cukup|sudah\\s+cukup|gak\\s+jadi|nggak\\s+jadi|tidak\\s+jadi|hentikan)[.!?,\\s]*$"),
        Regex("\\b(batalkan|hentikan|stop|berhenti)\\s+(?:tugas|aksi|kerjaan|proses|eksekusi|ini|dulu|sekarang)\\b"),
        // Thai cancel-task commands
        Regex("^(ยกเลิก|หยุด|พอ|พอแล้ว|ยกเลิกงาน|ยกเลิกคำสั่ง|ไม่ต้องทำแล้ว|ช่างมัน|ไม่เอาแล้ว|ไม่ต้อง)[.!?,\\s]*$"),
        Regex("(ยกเลิกงาน|ยกเลิกคำสั่ง|ยกเลิกการทำงาน|หยุดทำงาน|หยุดก่อน|ไม่ต้องทำแล้ว|ไม่ต้องแล้ว|หยุดดำเนินการ)")
    )

    /**
     * Detects quick task-cancel / stop-action commands ("stop", "batal", "cukup", "jangan", "batalkan tugas")
     * that abort an active autonomous task or silence speech WITHOUT killing the Live Voice Shell!
     */
    fun parseCancelTaskCommand(userUtterance: String): Boolean {
        val clean = normalizeSpeech(userUtterance)
        if (clean.length < 2) return false
        if (stopExclusionActionRegex.containsMatchIn(clean)) return false
        return cancelTaskCommandPatterns.any { it.containsMatchIn(clean) }
    }

    private val indonesianSpokenNumberWords = mapOf(
        "satu" to 1, "se" to 1, "dua" to 2, "tiga" to 3, "empat" to 4, "lima" to 5,
        "enam" to 6, "tujuh" to 7, "delapan" to 8, "sembilan" to 9, "sepuluh" to 10,
        "lima belas" to 15, "dua puluh" to 20, "tiga puluh" to 30, "setengah" to 30
    )

    private val thaiSpokenNumberWords = mapOf(
        "หนึ่ง" to 1, "สอง" to 2, "สาม" to 3, "สี่" to 4, "ห้า" to 5,
        "หก" to 6, "เจ็ด" to 7, "แปด" to 8, "เก้า" to 9, "สิบ" to 10,
        "สิบห้า" to 15, "ยี่สิบ" to 20, "สามสิบ" to 30
    )

    /**
     * Deterministically detects when the user tells Sky to stop listening / go quiet / sleep
     * (optionally with a snooze duration like "berhenti mendengarkan 5 menit" or "diam dulu 10 menit").
     * Guarantees instant <100ms mute/stop even if the LLM only responds verbally without calling a tool!
     */
    private val ambiguousSingleStopWords = setOf(
        "diam", "diem", "stop", "berhenti", "cukup", "selesai",
        "เงียบ", "หยุด", "พอ", "พอแล้ว", "หยุดฟัง"
    )

    fun parseStopListeningCommand(userUtterance: String): StopListeningMatch? {
        val clean = normalizeSpeech(userUtterance)
        if (clean.length < 2) return null
        // A genuine stop command is a short utterance. Long task speech (e.g. a full scrolling
        // instruction that happens to contain "จนพอแล้ว") must never terminate the Live session.
        if (clean.length > 96) return null
        if (stopExclusionActionRegex.containsMatchIn(clean)) return null
        val matched = stopListeningCommandPatterns.firstOrNull { it.containsMatchIn(clean) } ?: return null
        return StopListeningMatch(
            snoozeMinutes = extractSnoozeMinutes(clean),
            matchedPhrase = matched.find(clean)?.value.orEmpty(),
            isAmbiguousSingleWord = clean in ambiguousSingleStopWords
        )
    }

    private fun extractSnoozeMinutes(normalized: String): Int? {
        // Check explicit digit durations: "5 menit", "10 minute", "1 jam", "2 hour"
        Regex("\\b(\\d{1,3})\\s*(menit|minute|minutes|min)\\b").find(normalized)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.coerceIn(1, 180)
        }
        Regex("\\b(\\d{1,2})\\s*(jam|hour|hours)\\b").find(normalized)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.let { (it * 60).coerceIn(1, 180) }
        }
        if (normalized.contains("setengah jam")) return 30
        if (normalized.contains("sejam") || normalized.contains("satu jam")) return 60
        // Spoken Indonesian numbers: "lima menit", "sepuluh menit", "tiga puluh menit"
        for ((word, num) in indonesianSpokenNumberWords) {
            if (Regex("\\b${Regex.escape(word)}\\s+menit\\b").containsMatchIn(normalized)) {
                return num.coerceIn(1, 180)
            }
        }
        // Thai durations: "5 นาที", "2 ชั่วโมง", "ครึ่งชั่วโมง", "ห้านาที"
        Regex("(\\d{1,3})\\s*นาที").find(normalized)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.coerceIn(1, 180)
        }
        Regex("(\\d{1,3})\\s*ชั่วโมง").find(normalized)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.let { (it * 60).coerceIn(1, 180) }
        }
        if (normalized.contains("ครึ่งชั่วโมง")) return 30
        if (normalized.contains("หนึ่งชั่วโมง") || normalized.contains("ชั่วโมงเดียว")) return 60
        for ((word, num) in thaiSpokenNumberWords) {
            if (Regex("${Regex.escape(word)}\\s*นาที").containsMatchIn(normalized)) {
                return num.coerceIn(1, 180)
            }
            if (Regex("${Regex.escape(word)}\\s*ชั่วโมง").containsMatchIn(normalized)) {
                return (num * 60).coerceIn(1, 180)
            }
        }
        return null
    }

    fun isPureActionTool(toolName: String, controlArg: String? = null): Boolean {
        if (toolName in pureActionTools) return true
        if (toolName == "device_control") {
            val ctrl = controlArg?.lowercase(Locale.ROOT)?.trim().orEmpty()
            return ctrl.isNotBlank() && ctrl !in queryDeviceControls
        }
        return false
    }

    fun userExpectsVerbalAnswer(userUtterance: String): Boolean {
        val clean = userUtterance.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false
        return verbalExpectationPatterns.any { it.containsMatchIn(clean) }
    }

    fun toolResultNeedsSpeech(resultText: String): Boolean {
        if (resultText.startsWith("ACTION_BLOCKED_AMBIGUOUS_APP")) return true
        if (resultText.startsWith("ACTION_BLOCKED_") ||
            resultText.startsWith("ACTION_CANCELLED_BY_USER") ||
            resultText.startsWith("UI_TREE_UPDATED:")
        ) {
            return false
        }
        val lower = resultText.lowercase(Locale.ROOT)
        return errorOrQuestionSignals.any { lower.contains(it.lowercase(Locale.ROOT)) }
    }

    fun shouldSilencePostToolChatter(
        userUtterance: String,
        executedTools: List<Pair<String, String?>>,
        toolResults: List<String>
    ): Boolean {
        if (executedTools.isEmpty()) return false
        if (userExpectsVerbalAnswer(userUtterance)) return false
        if (executedTools.any { (name, ctrl) -> !isPureActionTool(name, ctrl) }) return false
        if (toolResults.any { toolResultNeedsSpeech(it) }) return false
        return true
    }

    fun isImportantModelReply(outputText: String): Boolean {
        val lower = outputText.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (passiveUserInstructionChatterRegex.containsMatchIn(lower) && !lower.contains("?")) {
            return false
        }
        return importantModelSpeechPatterns.any { it.containsMatchIn(lower) }
    }

    private val explicitForeignLanguageRequestRegex = Regex(
        "\\b(terjemah\\w*|translate|arti\\s+kata|artinya\\s+dalam|bahasa\\s+(inggris|jepang|korea|mandarin|cina|arab|prancis|jerman|spanyol)|english|in\\s+english|pakai\\s+inggris|ngomong\\s+inggris|ucapkan\\s+dalam|arti\\s+bahasa)\\b|" +
            "(แปลภาษา|แปลเป็น|แปลว่า|ภาษาอังกฤษ|เป็นภาษาอังกฤษ|พูดภาษาอังกฤษ|ภาษาอื่น|ภาษาต่างประเทศ|อ่านเป็นอังกฤษ)"
    )

    private val explicitRepeatRequestRegex = Regex(
        "\\b(ulang\\w*|repeat|dua\\s+kali|2\\s+kali|sebutkan\\s+lagi)\\b|(พูดอีก|อีกครั้ง|ซ้ำ|ทวนอีก|อีกที)"
    )

    // Foreign non-Latin scripts: Japanese (Hiragana/Katakana), CJK, Korean Hangul, Arabic, Cyrillic, Devanagari
    // (Thai is EXCLUDED here and handled separately as the expected language below)
    private val nonLatinScriptRegex = Regex(
        "[\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF\\u0600-\\u06FF\\u0400-\\u04FF\\u0900-\\u097F]"
    )

    private val thaiScriptRegex = Regex("[\\u0E00-\\u0E7F]")

    private val unmistakableEnglishPhrasePatterns = listOf(
        Regex("\\b(i\\s+(?:can|will|would|have|am|did|cannot|can't|won't|don't|didn't|just|also|see))\\b"),
        Regex("\\b(i'm|i'll|i've|i'd|you're|you've|you'll|that's|there's|here's|it's|what's|let's|don't|can't|won't|didn't|doesn't|isn't|aren't|couldn't|wouldn't)\\b"),
        Regex("\\b(here\\s+(?:is|are)|how\\s+can\\s+i|what\\s+would\\s+you|would\\s+you\\s+like|do\\s+you\\s+want|let\\s+me|of\\s+course|no\\s+problem|you\\s+are\\s+welcome|thank\\s+you)\\b"),
        Regex("\\b(the\\s+(?:screen|app|battery|volume|time|phone|page|button|video|song|weather|settings|device|storage|alarm|timer))\\b"),
        Regex("\\b(sure\\s*,|certainly\\s*,|sorry\\s*,|got\\s+it\\s*[.,!?]?|all\\s+set\\s*[.,!?]?|please\\s+(?:let|tell|wait|try|confirm)|hello\\s*,?\\s*how|hi\\s+there|good\\s+(?:morning|afternoon|evening))\\b"),
        Regex("^(?:okay\\s*,?\\s*|sure\\s*,?\\s*|alright\\s*,?\\s*)?(?:opening|closing|scrolling|tapping|turning|lowering|raising|increasing|decreasing|checking|searching|playing|setting|showing)\\s+[a-z0-9]"),
        Regex("^(?:done|alright|certainly|absolutely|understood|got\\s+it|no\\s+problem|you're\\s+welcome)\\s*[.!?]*$")
    )

    private val englishGrammarStopWords = setOf(
        "the", "is", "are", "was", "were", "your", "you", "this", "that", "with", "from",
        "have", "has", "will", "would", "could", "should", "can", "please", "now",
        "currently", "about", "into", "for", "and", "not", "here", "there", "what",
        "which", "where", "when", "how", "my", "me", "we", "they", "their", "been",
        "being", "just", "very", "also", "going", "need", "want", "help", "sure", "sorry"
    )

    private val indonesianCommonWords = setOf(
        "yang", "dan", "di", "ke", "dari", "ini", "itu", "saya", "aku", "kamu", "anda",
        "sudah", "udah", "belum", "bisa", "tidak", "tak", "gak", "nggak", "mau", "ada",
        "untuk", "buat", "dengan", "lagi", "sekarang", "layar", "baterai", "buka", "tutup",
        "geser", "ketuk", "cari", "jam", "menit", "detik", "persen", "halo", "hai", "baik",
        "siap", "maaf", "tolong", "ya", "nih", "deh", "dong", "kalau", "kalo", "atau",
        "tapi", "pada", "dalam", "akan", "saja", "aja", "masih", "sedang", "telah", "hp"
    )

    private val duplicateStopWords = setOf(
        "ya", "oke", "ok", "baik", "siap", "dan", "di", "ke", "yang", "ini", "itu", "nya", "nih", "deh",
        "ครับ", "ค่ะ", "คะ", "นะ", "จ้า", "โอเค", "ค่า"
    )

    /**
     * Detects when a preview Live model spontaneously repeats the same or paraphrased reply
     * without any new user speech (e.g., triggered by acoustic residual or stale turn state).
     */
    fun isDuplicateUnpromptedReply(
        currentReply: String,
        previousReply: String,
        elapsedSincePreviousMs: Long,
        hadNewUserInput: Boolean
    ): Boolean {
        if (hadNewUserInput) return false
        if (elapsedSincePreviousMs > 30_000L) return false
        val cur = normalizeSpeech(currentReply)
        val prev = normalizeSpeech(previousReply)
        if (cur.length < 8 || prev.length < 8) return false
        if (cur == prev || prev.startsWith(cur) || cur.startsWith(prev)) return true

        // Catch lightly paraphrased repeats (e.g. "Baterai kamu 85 persen" vs "Baterai 85 persen sekarang")
        val curTokens = meaningfulWords(cur)
        val prevTokens = meaningfulWords(prev)
        if (curTokens.size >= 3 && prevTokens.size >= 3) {
            val shared = curTokens.count { it in prevTokens }
            val minSize = minOf(curTokens.size, prevTokens.size)
            if (shared >= 2 && (shared.toFloat() / minSize.toFloat()) >= 0.55f) {
                return true
            }
        }
        return false
    }

    /**
     * Detects when a native-audio model stutters or repeats the exact same sentence/phrase
     * multiple times inside a SINGLE turn (e.g. "Baterai 80 persen. Baterai 80 persen.").
     */
    fun hasIntraTurnRepetition(
        currentTurnText: String,
        lastUserUtterance: String = ""
    ): Boolean {
        if (explicitRepeatRequestRegex.containsMatchIn(lastUserUtterance.lowercase(Locale.ROOT))) {
            return false
        }
        // 1. Check ADJACENT repeated sentences separated by punctuation (allows structured comparisons/lists!)
        val sentences = currentTurnText
            .split(Regex("[.!?\\n]+"))
            .map { normalizeSpeech(it) }
            .filter { it.length >= 16 }
        if (sentences.size >= 2) {
            val latest = sentences.last()
            val prev = sentences[sentences.lastIndex - 1]
            if (latest == prev || (latest.length >= 20 && (latest.startsWith(prev) || prev.startsWith(latest)))) {
                return true
            }
            val latestTokens = meaningfulWords(latest)
            val prevTokens = meaningfulWords(prev)
            if (latestTokens.size >= 4 && prevTokens.size >= 4) {
                val shared = latestTokens.count { it in prevTokens }
                val minSize = minOf(latestTokens.size, prevTokens.size)
                if (shared >= 4 && (shared.toFloat() / minSize.toFloat()) >= 0.85f) {
                    return true
                }
            }
        }
        // 2. Check ADJACENT repeated contiguous 5-word stutter phrases (within 8 words of previous occurrence)
        val words = normalizeSpeech(currentTurnText).split(" ").filter { it.isNotEmpty() }
        if (words.size >= 10) {
            val lastPos = HashMap<String, Int>()
            for (i in 0..(words.size - 5)) {
                val gram = "${words[i]} ${words[i + 1]} ${words[i + 2]} ${words[i + 3]} ${words[i + 4]}"
                val prevIdx = lastPos[gram]
                if (gram.length >= 20 && prevIdx != null && (i - prevIdx) <= 8) {
                    return true
                }
                lastPos[gram] = i
            }
        }
        return false
    }

    private val assistantChoiceQuestionRegex = Regex(
        "(\\?|\\b(atau|pilih|mana|yakin|mau|apakah|boleh|lanjut)\\b|หรือ|หรือเปล่า|ไหม|มั้ย|เลือก|ยืนยัน|ตกลง)"
    )

    /**
     * Detects when built-in phone speaker echo sneaks into Gemini's inputTranscription right after
     * Sky finishes speaking, preventing acoustic feedback from triggering another reply loop.
     *
     * CRITICAL ANTI-DEADLOCK:
     * - Tight <= 580ms post-speaker window (not 1800ms!) so legitimate rapid user replies are NEVER dropped.
     * - If Sky just asked the user a choice/confirmation question ("Kiri atau kanan?", "Shopee atau Tokopedia?"),
     *   NEVER drop short 1-3 word answers ("Yang kanan", "Shopee", "Kirim") as self-echo!
     */
    fun isLikelySelfEchoTranscript(
        userDelta: String,
        lastAssistantReply: String,
        elapsedSinceSpeakerActiveMs: Long,
        isHeadsetConnected: Boolean
    ): Boolean {
        if (isHeadsetConnected) return false
        if (elapsedSinceSpeakerActiveMs > 1_150L) return false
        val normDelta = normalizeSpeech(userDelta)
        if (normDelta.isEmpty()) return true
        // Tiny 1-2 char acoustic pops right after speaker stops
        if (normDelta.length <= 2 && elapsedSinceSpeakerActiveMs <= 550L) return true
        val normReply = normalizeSpeech(lastAssistantReply)
        if (normReply.isEmpty()) return false
        // ANTI-DEADLOCK: If Sky just asked a question/choice ("Kiri atau kanan?", "Shopee atau Tokopedia?"),
        // NEVER drop short 1-4 word user answers ("Yang kanan", "Shopee", "Kirim") as self-echo!
        val deltaWords = normDelta.split(" ").filter { it.isNotEmpty() }
        if (deltaWords.size <= 4 && assistantChoiceQuestionRegex.containsMatchIn(lastAssistantReply.lowercase(Locale.ROOT))) {
            return false
        }
        if (normDelta.length >= 5 && normReply.contains(normDelta)) return true
        val sigDeltaWords = deltaWords.filter { it.length >= 3 }
        if (sigDeltaWords.isEmpty()) return false
        val replyWords = normReply.split(" ").filter { it.length >= 3 }.toSet()
        val overlap = sigDeltaWords.count { it in replyWords }
        return overlap.toFloat() / sigDeltaWords.size.toFloat() >= 0.65f
    }

    /**
     * Detects when Gemini Live drifts into English or another foreign language despite the
     * Thai (or legacy Indonesian) system lock, while honoring `preferredLanguageTag` (e.g. en-US),
     * treating Thai script as the EXPECTED language, and allowing Sky to quote English/CJK titles
     * naturally inside a Thai sentence.
     */
    fun isForeignLanguageDrift(
        modelOutput: String,
        lastUserUtterance: String,
        preferredLanguageTag: String = "th-TH"
    ): Boolean {
        val pref = preferredLanguageTag.lowercase(Locale.ROOT)
        if (pref.startsWith("en")) return false
        val raw = modelOutput.trim()
        if (raw.length < 4) return false
        val userLower = lastUserUtterance.trim().lowercase(Locale.ROOT)
        if (userLower.isNotEmpty() && explicitForeignLanguageRequestRegex.containsMatchIn(userLower)) {
            return false
        }
        // Strip quoted titles/button labels ("How Can I Build AI", 'No Problem') before language checks
        val unquoted = raw.replace(Regex("[\"'][^\"']{1,90}[\"']"), " ").trim()
        val lower = unquoted.lowercase(Locale.ROOT)
        val words = normalizeSpeech(lower).split(" ").filter { it.isNotEmpty() }

        // Default lock: Thai. Thai script is the expected language and is NEVER flagged as drift.
        if (pref.isBlank() || pref.startsWith("th")) {
            // If user themselves spoke English in this turn, match their language naturally!
            if (userLower.isNotEmpty()) {
                val userWords = normalizeSpeech(userLower).split(" ").filter { it.isNotEmpty() }
                val userEng = userWords.count { it in englishGrammarStopWords }
                val userThai = thaiScriptRegex.findAll(userLower).count()
                if (userWords.size >= 3 && userEng >= 2 && userThai == 0) return false
            }
            val thaiCount = thaiScriptRegex.findAll(unquoted).count()
            val foreignScriptCount = nonLatinScriptRegex.findAll(unquoted).count()
            // Other non-Latin scripts (CJK/Korean/Arabic/Cyrillic/Japanese) are foreign unless Thai dominates
            if (foreignScriptCount >= 2 && foreignScriptCount > thaiCount) return true
            // Normal Thai replies ALWAYS pass (even with a few English app names/loanwords)
            if (thaiCount >= 2) return false
            // No Thai script at all -> catch accidental English / clearly foreign replies
            if (unmistakableEnglishPhrasePatterns.any { it.containsMatchIn(lower) }) return true
            val engCount = words.count { it in englishGrammarStopWords }
            if (raw.length >= 24 && words.size >= 4 && engCount >= 3) return true
            if (words.size >= 3 && engCount >= 2 && engCount * 2 >= words.size) return true
            if (raw.length >= 12 && engCount >= 2) return true
            return false
        }

        // Legacy Indonesian / other-language lock (kept for compatibility)
        if (userLower.isNotEmpty()) {
            val userWords = normalizeSpeech(userLower).split(" ").filter { it.isNotEmpty() }
            val userEng = userWords.count { it in englishGrammarStopWords }
            val userIndo = userWords.count { it in indonesianCommonWords }
            if (userWords.size >= 3 && userEng >= 2 && userIndo == 0) return false
        }
        val indoCount = words.count { it in indonesianCommonWords }

        // 1. Foreign non-Latin script (Japanese/CJK/Korean/Arabic/Cyrillic) triggers immediately
        val nonLatinCount = nonLatinScriptRegex.findAll(unquoted).count()
        if (nonLatinCount >= 2 && indoCount < 2) return true

        // 2. Unmistakable English assistant sentences require >=16 chars so brief loanwords never misfire!
        if (raw.length >= 16 && indoCount < 2 && unmistakableEnglishPhrasePatterns.any { it.containsMatchIn(lower) }) {
            return true
        }

        // 3. English grammar word ratio check for longer multi-word outputs (>=24 chars)
        if (raw.length >= 24 && words.size >= 4) {
            val engCount = words.count { it in englishGrammarStopWords }
            if (engCount >= 3 && indoCount == 0) return true
            if (words.size >= 6 && engCount >= 3 && engCount >= indoCount * 3) return true
        }
        return false
    }

    private val multiStepOrFollowUpMarkers = Regex(
        "\\b(lalu|terus|trus|kemudian|habis\\s+itu|setelah\\s+itu|sambil|dan\\s+(?:cari\\w*|ketik\\w*|tulis\\w*|kirim\\w*|balas\\w*|putar|mainkan|play|scroll|geser|pilih|klik|ketuk|pencet|buka|cek|lihat|liat|tonton|nonton|telepon|telpon|buat|bikin|posting|post|hapus|pesan|beli|upload|unggah|matikan|nyalakan))\\b|" +
            "(แล้วก็|จากนั้น|ต่อด้วย|แล้วค่อย|และ\\s*(?:ค้นหา|พิมพ์|ส่ง|ตอบ|เล่น|เลื่อน|เลือก|แตะ|กด|เปิด|ดู|ลบ|ซื้อ|โทร))"
    )

    private val typingOrSearchIntentMarkers = Regex(
        "\\b(cari\\w*|search|find|ketik\\w*|tulis\\w*|type|write|" +
            "kirim\\w*|send|balas\\w*|reply|jawab|chat|pesan|dm|komentar|komen|comment|bilang\\w*|ucap\\w*|sapa|" +
            "posting|post|unggah|upload|buat|bikin|caption|judul|subjek|subject|isi\\w*|masukk?an|masukin|input|" +
            "putar|play|mainkan|setel|dengar\\w*|denger\\w*|nonton|tonton|lagu|video|film|" +
            "rute\\w*|arah\\w*|navigasi|maps|lokasi|alamat\\w*|pulang|rumah\\w*|kantor\\w*|url|website|link|" +
            "beli|order|checkout|banding\\w*|cek\\s+harga|harga|rekomendasi|tanya\\w*|terjemah\\w*|translate|" +
            "tambah\\w*|ubah|ganti|edit|rename|namai|simpan|catat|jadwal|alarm|pengingat|reminder|daftar\\w*|pakai|" +
            "yang\\s+tadi|lanjut\\w*|ulang\\w*|sama\\s+kayak|seperti\\s+tadi|itu\\s+tadi|barang\\s+yang\\s+sama|cek\\s+juga)\\b|" +
            "(ค้นหา|ค้น|พิมพ์|ส่งข้อความ|ส่ง|ตอบ|เล่น|เพลง|วิดีโอ|หนัง|เส้นทาง|นำทาง|แผนที่|ซื้อ|สั่งซื้อ|ราคา|คำแนะนำ|ถาม|แปล|" +
            "เพิ่ม|แก้ไข|เปลี่ยนชื่อ|บันทึก|จด|ตั้งปลุก|ตั้งเวลา|เตือน|ลิงก์|เว็บไซต์|ถ่ายรูป|อัดเสียง|โพสต์|แชท|ข้อความ|ค้นราคา)"
    )

    private val secondaryActionInOpenAppRegex = Regex(
        "\\b(lihat|liat|liatin|cek|story|stories|reels|gofood|goride|gocar|gopay|grabfood|grabcar|grabbike|" +
            "album|alarm|timer|selfie|telepon|telpon|call|tonton|nonton|scroll|geser|klik|ketuk|pencet|" +
            "pilih|saldo|foto|hapus|matikan|nyalakan|setting|pengaturan|profil|keranjang|chat|pesan|video|lagu|musik|dm|resep|dokumen|akun)\\b|" +
            "(ดู|สตอรี่|รีล|อัลบั้ม|ปลุก|ตัวจับเวลา|เซลฟี่|โทร|เลื่อน|แตะ|กด|เลือก|ยอดเงิน|รูปภาพ|ลบ|ตั้งค่า|โปรไฟล์|" +
            "ตะกร้า|แชท|ข้อความ|เพลง|วิดีโอ|ดิเอ็ม|สูตร|เอกสาร|บัญชี)"
    )

    private val openAppCorrectionMarkers = Regex(
        "\\b(buka|bukain|bukakan|open|launch|jalankan|masuk\\s+ke|pindah\\s+ke|bukan\\s+\\w+)\\b|(เปิด|เปิดแอป|เข้าไปใน|ไปที่|ไม่ใช่)"
    )

    private val openAppFillerWords = setOf(
        "coba", "tolong", "halo", "hai", "sky", "skydive", "buka", "bukain", "bukakan",
        "open", "launch", "jalankan", "masuk", "pindah", "ke", "aplikasi", "app",
        "game", "games", "permainan", "gim",
        "sekarang", "dong", "ya", "aja", "saja", "nih", "deh", "dulu", "bukan",
        "เปิด", "เปิดแอป", "ช่วย", "หน่อย", "ลอง", "ตอนนี้", "แอป", "แอปพลิเคชัน", "เกม",
        "ไม่ใช่", "สิ", "นะ", "ครับ", "ค่ะ", "ด้วย"
    )

    /**
     * Context-Aware Pure App-Open Detector:
     * Returns true ONLY when the user's utterance is purely asking to open/switch to an app
     * (e.g. "Coba buka Shopee sekarang", "Buka Tokopedia", "Shopee bukan Shop") with ZERO
     * secondary task/action tokens!
     * - If [openedAppName] is provided, verifies that 0 non-app action tokens remain so
     *   "Buka IG liat story Dafa", "Buka WA telepon Mama", "Buka chat Dafa", "Buka BCA cek saldo"
     *   are NEVER prematurely cut off!
     */
    fun isPureOpenAppUtterance(
        userUtterance: String,
        openedAppName: String = "",
        openedPackage: String = ""
    ): Boolean {
        val clean = normalizeSpeech(userUtterance)
        if (clean.isEmpty()) return false
        if (multiStepOrFollowUpMarkers.containsMatchIn(clean)) return false
        if (typingOrSearchIntentMarkers.containsMatchIn(clean)) return false
        if (secondaryActionInOpenAppRegex.containsMatchIn(clean)) return false

        val words = clean.split(" ").filter { it.isNotBlank() }
        val hasExplicitOpenWord = openAppCorrectionMarkers.containsMatchIn(clean)

        if (openedAppName.isNotBlank() || openedPackage.isNotBlank()) {
            val appTokens = buildAppMatchTokenSet(openedAppName, openedPackage)
            val hasAppMention = words.any { matchesAppToken(it, appTokens) } ||
                (words.size >= 2 && (0 until words.lastIndex).any { matchesAppToken("${words[it]}${words[it + 1]}", appTokens) })
            val remaining = words.filter { tok ->
                tok.isNotBlank() &&
                    tok !in openAppFillerWords &&
                    !matchesAppToken(tok, appTokens) &&
                    // Allow corrected misheard app word immediately after "bukan" (e.g. "Shopee bukan Shop")
                    !(clean.contains("bukan $tok") || clean.contains("ไม่ใช่ $tok"))
            }
            if (hasExplicitOpenWord) {
                return remaining.isEmpty()
            }
            // ASR-tolerant pure app-open: catches clipped/misheard open verb like "Puca Instagram",
            // "Muka Shopee", "Boka Tokopedia", or bare "Instagram" when there are ZERO task verbs
            // and at most 1 short non-task prefix word beside the opened app name!
            if (hasAppMention && words.size <= 4 && remaining.size <= 1) {
                val extra = remaining.firstOrNull().orEmpty()
                if (extra.isEmpty() || extra.length <= 6) {
                    return true
                }
            }
            return false
        }
        return hasExplicitOpenWord
    }

    /**
     * Context-Aware Guard against hallucinated `type_text` / search queries:
     * - Blocks unrequested hallucinations (e.g. "casing samsung z fold 7" when user only said "Buka Shopee").
     * - Honors natural Indonesian suffixes (`-in`, `-nya`), 2-turn confirmations (`"Iya, gas"` after
     *   Sky proposed a draft/search), cross-app carry-over (`"Cek juga di Shopee"`), and saved
     *   personal memory facts (`"Ayo pulang ke rumah"` -> saved home address)!
     */
    fun isTypeOrSearchAuthorized(
        userUtterance: String,
        textOrQuery: String,
        recentUserTurns: List<String> = emptyList(),
        memoryFactValues: List<String> = emptyList()
    ): Boolean {
        val cleanUser = normalizeSpeech(userUtterance)
        if (cleanUser.isEmpty()) return false
        val userWords = cleanUser.split(" ").filter { it.isNotBlank() }

        // Block ONLY when current turn is unambiguously:
        // (a) a bare "buka <knownApp>" or "<knownApp> bukan <wrongApp>" app-open command, OR
        // (b) a pure directional scroll ("geser ke bawah", "scroll up") with zero search/typing words!
        val isPureScrollOnly = Regex("^(?:coba\\s+|tolong\\s+|ช่วย\\s*|กรุณา\\s*)?(?:geser|scroll|gulir|เลื่อน|ปัด)(?:\\s+ke)?\\s*(?:atas|bawah|kiri|kanan|ขึ้น|ลง|ซ้าย|ขวา|บน|ล่าง|up|down|left|right)(?:\\s+\\w+)?$")
            .matches(cleanUser)
        if (isPureScrollOnly) return false

        val nonFiller = userWords.filter { tok ->
            tok !in openAppFillerWords && !(cleanUser.contains("bukan $tok") || cleanUser.contains("ไม่ใช่ $tok"))
        }
        val isBareKnownAppOpen = openAppCorrectionMarkers.containsMatchIn(cleanUser) &&
            !multiStepOrFollowUpMarkers.containsMatchIn(cleanUser) &&
            !typingOrSearchIntentMarkers.containsMatchIn(cleanUser) &&
            !secondaryActionInOpenAppRegex.containsMatchIn(cleanUser) &&
            nonFiller.size in 1..2 &&
            nonFiller.all { tok ->
                appSynonymGroups.any { grp -> matchesAppToken(tok, grp) }
            }
        if (isBareKnownAppOpen) return false

        // All other active user turns (explicit requests, natural indirect commands, creative drafts,
        // multi-turn answers like "Yang pertama di kiri", English commands, or follow-ups) are authorized!
        return true
    }

    private val explicitExternalDeepActionVerbRegex = Regex(
        "\\b(cari\\w*|search|find|google|browsing|web|url|link|website|http|youtube|yt|spotify|lagu|musik|video|" +
            "shopee|tokopedia|tokped|beli|belanja|harga|maps|peta|rute\\w*|navigasi|arah\\w*|pulang|alamat\\w*|" +
            "play\\s*store|install|unduh|download|wa|whatsapp|chat\\s+ke|hubungi)\\b|" +
            "(ค้นหา|ค้น|ค้นเว็บ|เว็บ|ลิงก์|เว็บไซต์|ยูทูบ|เพลง|วิดีโอ|หนัง|ช้อปปี้|ลาซาด้า|ซื้อ|ช้อป|ราคา|แผนที่|เส้นทาง|" +
            "นำทาง|กลับบ้าน|ที่อยู่|ดาวน์โหลด|ติดตั้ง|วอทส์แอพ|แชท|โทรหา)"
    )

    /**
     * Strict guard for external `deep_action` launches (web_search, youtube_search, shopee_search, etc.)
     * that leave the current foreground app: blocks Bidi audio-model hallucinations like
     * `web_search("best beginner books for digital marketing")` when the user only said
     * `"Aku sudah membuka dua kartu, sekarang giliranmu."`!
     */
    fun isExternalDeepActionAuthorized(
        userUtterance: String,
        queryOrUri: String,
        recentUserTurns: List<String> = emptyList(),
        memoryFactValues: List<String> = emptyList()
    ): Boolean {
        if (!isTypeOrSearchAuthorized(userUtterance, queryOrUri, recentUserTurns, memoryFactValues)) return false
        val combinedContext = normalizeSpeech(
            (listOf(userUtterance) + recentUserTurns.takeLast(2) + memoryFactValues).joinToString(" ")
        )
        if (explicitExternalDeepActionVerbRegex.containsMatchIn(combinedContext)) return true
        val queryTokens = normalizeSpeech(queryOrUri).split(" ").filter { it.length >= 4 }
        if (queryTokens.isEmpty()) return false
        val contextTokens = combinedContext.split(" ").filter { it.length >= 4 }.toSet()
        return queryTokens.any { qt ->
            contextTokens.any { ct -> ct == qt || ct.contains(qt) || qt.contains(ct) }
        }
    }

    private val appSynonymGroups: List<Set<String>> = listOf(
        setOf("whatsapp", "wa", "watsap", "whatsap"),
        setOf("instagram", "ig", "insta"),
        setOf("youtube", "yt", "yutub"),
        setOf("tokopedia", "tokped"),
        setOf("shopee", "shope", "shopy", "sopi", "shopi"),
        setOf("tiktok", "tt"),
        setOf("twitter", "x", "twit"),
        setOf("telegram", "tele", "tg"),
        setOf("spotify"),
        setOf("maps", "gmaps", "peta", "แผนที่"),
        setOf("camera", "kamera", "กล้อง"),
        setOf("gallery", "galeri", "แกลเลอรี", "รูปภาพ"),
        setOf("settings", "setelan", "pengaturan", "ตั้งค่า"),
        setOf("chrome", "browser", "google"),
        setOf("gmail", "email", "mail"),
        setOf("notes", "catatan", "note", "memo", "บันทึก", "โน้ต"),
        setOf("calendar", "kalender", "ปฏิทิน"),
        setOf("clock", "jam", "นาฬิกา", "นาฬิกาปลุก"),
        setOf("facebook", "fb", "pesbuk"),
        setOf("gojek"),
        setOf("grab"),
        setOf("playstore", "play", "store"),
        setOf("files", "myfiles", "berkas", "file", "ไฟล์"),
        setOf("voicenote", "recorder", "perekam", "อัดเสียง"),
        setOf("dialer", "phone", "telepon", "telpon", "โทรศัพท์", "โทร"),
        setOf("contacts", "kontak", "รายชื่อ", "รายชื่อผู้ติดต่อ"),
        setOf("messages", "sms"),
        setOf("bca", "mbca", "mybca"),
        setOf("bri", "brimo"),
        setOf("bni", "wondr"),
        setOf("mandiri", "livin"),
        setOf("chatgpt", "gpt"),
        setOf("mobilelegends", "ml", "mlbb"),
        setOf("weather", "cuaca", "สภาพอากาศ", "อากาศ"),
        setOf("translate", "penerjemah", "แปลภาษา", "แปล"),
        setOf("calculator", "kalkulator", "เครื่องคิดเลข")
    )

    private val implicitAppLaunchTaskRegex = Regex(
        "\\b(cari\\w*|kirim\\w*|balas\\w*|chat|pesan|dm|telepon|telpon|call|video|lagu|musik|putar|mainkan|nonton|tonton|film|" +
            "rute\\w*|arah\\w*|navigasi|foto|rekam|selfie|story|posting|post|buat|bikin|catat|alarm|timer|jadwal|" +
            "email|belanja|beli|cek|lihat|liat|baca|pesan\\s+makan|ojek|taksi|transfer|bayar|scan|qris|edit|main|game|" +
            "balik\\s+ke\\s+aplikasi|aplikasi\\s+tadi|favorit\\w*)\\b|" +
            "(ค้นหา|ค้น|ส่ง|ตอบ|แชท|ข้อความ|โทร|วิดีโอ|เพลง|เล่น|ดู|หนัง|เส้นทาง|นำทาง|ถ่ายรูป|อัดเสียง|สตอรี่|โพสต์|" +
            "สร้าง|จด|ปลุก|ตัวจับเวลา|ปฏิทิน|อีเมล|ช้อป|ซื้อ|อ่าน|สั่งอาหาร|เรียกรถ|โอน|จ่าย|สแกน|แก้ไข|เล่นเกม|เกม|" +
            "กลับไปแอป|แอปก่อนหน้า|รายการโปรด)"
    )

    private fun buildAppMatchTokenSet(appName: String, resolvedPackage: String): Set<String> {
        val rawTokens = normalizeSpeech("$appName ${resolvedPackage.substringAfterLast('.')}")
            .split(" ")
            .filter { it.isNotBlank() && it !in setOf("com", "android", "app", "id", "mobile", "pro") }
            .toMutableSet()
        // Add space-joined form & 2/3-token prefix joins ("cap cut" <-> "capcut", "2 3 4 Player" <-> "234")
        val nameWords = normalizeSpeech(appName).split(" ").filter { it.isNotBlank() }
        val joined = nameWords.joinToString("")
        if (joined.length >= 3) rawTokens.add(joined)
        if (nameWords.size >= 2) rawTokens.add(nameWords.take(2).joinToString(""))
        if (nameWords.size >= 3) rawTokens.add(nameWords.take(3).joinToString(""))
        val synGroup = appSynonymGroups.firstOrNull { grp ->
            rawTokens.any { t -> t in grp || grp.any { g -> g.length >= 4 && t.contains(g) } }
        }
        if (synGroup != null) rawTokens.addAll(synGroup)
        return rawTokens
    }

    private fun matchesAppToken(userWord: String, targetTokens: Set<String>): Boolean {
        if (userWord in targetTokens) return true
        if (userWord.length >= 3 && targetTokens.any { t ->
                t.length >= 3 && (t.contains(userWord) || userWord.contains(t)) &&
                    (minOf(t.length, userWord.length).toFloat() / maxOf(t.length, userWord.length).toFloat() >= 0.60f)
            }
        ) {
            return true
        }
        if (userWord.length >= 4 && targetTokens.any { t -> t.length >= 4 && normalizedSimilarity(userWord, t) >= 0.62f }) {
            return true
        }
        return false
    }

    /**
     * Universal App-Name Grounding Guard for `open_app`:
     * Prevents guessing an unrelated app from a clipped 1-word fragment like "Tobi" -> "Tokopedia",
     * while supporting space-split ASR ("Cap cut" -> "CapCut", "Bli bli" -> "Blibli"), short bank/app
     * names ("mBCA", "BRI", "SMS", "GPT", "ML"), Indonesian aliases ("Berkas", "Telepon", "Kontak"),
     * and legitimate multi-word task launches!
     */
    fun isOpenAppAuthorized(
        userUtterance: String,
        appName: String,
        resolvedPackage: String = ""
    ): Boolean {
        val cleanUser = normalizeSpeech(userUtterance)
        if (cleanUser.isEmpty()) return false
        val targetTokens = buildAppMatchTokenSet(appName, resolvedPackage)
        if (targetTokens.isEmpty()) return true

        val userWords = cleanUser.split(" ").filter { it.isNotBlank() }
        val nonFillerWords = userWords.filter { it !in openAppFillerWords && it !in duplicateStopWords }
        val bigrams = if (nonFillerWords.size >= 2) {
            (0 until nonFillerWords.lastIndex).map { "${nonFillerWords[it]}${nonFillerWords[it + 1]}" }
        } else emptyList()

        val hasDirectOrFuzzyAppMatch = (nonFillerWords + bigrams).any { uw ->
            matchesAppToken(uw, targetTokens)
        }
        if (hasDirectOrFuzzyAppMatch) return true

        // Reject clipped 1-word ASR noise fragments (e.g. "Tobi" or "buka Tobi" -> "Tokopedia"),
        // while allowing ALL real multi-word commands ("Buka cuaca hari ini", "Hitung 25 kali 48")
        // AND natural 2-turn choice replies ("Yang oren", "Yang pertama", "Yang kanan")!
        if (nonFillerWords.size >= 2 || (userWords.size >= 2 && (cleanUser.startsWith("yang ") || cleanUser.startsWith("อัน") || cleanUser.startsWith("แบบ")))) return true
        return false
    }

    private fun normalizedSimilarity(a: String, b: String): Float {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshteinDistance(a, b)
        return 1f - (dist.toFloat() / maxLen.toFloat())
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    /**
     * Universal Unprompted Tool Call Guard (protects ALL apps — Tokopedia, WhatsApp, Instagram, etc.):
     * Ensures Gemini Live NEVER executes autonomous UI/device tools merely because the user manually
     * opened an app or a live screen frame arrived, unless the user explicitly issued a command
     * in the current active turn (or we are continuing an already-authorized multi-step tool chain).
     */
    fun isToolCallAuthorized(
        hasAuthorizedUserTurn: Boolean,
        awaitingPostToolChain: Boolean,
        includeTranscription: Boolean,
        lastGenuineMicSpeechAtMs: Long,
        lastTurnResetAtMs: Long,
        postToolChainGraceActive: Boolean = false
    ): Boolean {
        if (hasAuthorizedUserTurn || awaitingPostToolChain || postToolChainGraceActive) return true
        // Fallback ONLY when server inputTranscription is disabled on legacy models:
        // require genuine physical user speech strictly AFTER the previous turn ended.
        if (!includeTranscription && lastGenuineMicSpeechAtMs > lastTurnResetAtMs) return true
        return false
    }

    private fun meaningfulWords(normalized: String): Set<String> =
        normalized.split(" ")
            .filter { it.length >= 2 && it !in duplicateStopWords }
            .toSet()

    private fun normalizeSpeech(raw: String): String =
        raw.lowercase(Locale.ROOT)
            // Keep Thai script (\u0E00..\u0E7F) alongside Latin/digits so Thai commands survive normalization
            .replace(Regex("[^a-z0-9\\u0E00-\\u0E7F\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}

/**
 * Per-turn deterministic circuit breaker for Gemini Live tool calls.
 * Prevents phantom repeat loops (e.g., 7x swipe_screen, 5x tap_xy on the same spot, or 8x Back)
 * while still honoring explicit multi-step user requests ("cari termurah", "geser 3 kali", etc.)
 * and always allowing fresh commands on the next user utterance.
 */
class LiveTurnActionTracker {

    data class Decision(
        val allowed: Boolean,
        val blockReason: String = ""
    )

    private data class RecordedAction(
        val toolName: String,
        val packageName: String,
        val argKey: String,
        val xNorm: Int,
        val yNorm: Int,
        val atMs: Long,
        val cost: Int = 1
    )

    private val lock = Any()
    private var currentTurnKey: String? = null
    private var currentTurnText: String = ""
    private val actionsInTurn = mutableListOf<RecordedAction>()

    fun onUserSpeech(turnKey: String?, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            val isNewTurn = turnKey.isNullOrBlank() || turnKey != currentTurnKey
            if (isNewTurn) {
                currentTurnKey = turnKey
                currentTurnText = clean
                actionsInTurn.clear()
            } else if (!currentTurnText.endsWith(clean)) {
                currentTurnText = (currentTurnText + " " + clean).trim().takeLast(240)
            }
        }
    }

    fun resetTurn() {
        synchronized(lock) {
            currentTurnKey = null
            currentTurnText = ""
            actionsInTurn.clear()
        }
    }

    fun checkAndRecord(
        toolName: String,
        packageName: String,
        argKey: String = "",
        xNorm: Int = -1,
        yNorm: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
        cost: Int = 1
    ): Decision = synchronized(lock) {
        val normPkg = packageName.trim().lowercase(Locale.ROOT)
        val normKey = argKey.trim().lowercase(Locale.ROOT)
        val explicitCount = extractExplicitRepeatCount(currentTurnText)
        val multiStepIntent = hasMultiStepIntent(currentTurnText)

        when (toolName) {
            "system_key" -> {
                val maxAllowed = when {
                    explicitCount != null -> explicitCount.coerceIn(1, 10)
                    multiStepIntent -> 14
                    else -> 1
                }
                val sameKeyCount = actionsInTurn.count { it.toolName == "system_key" && it.argKey == normKey }
                if (sameKeyCount >= maxAllowed) {
                    return Decision(
                        allowed = false,
                        blockReason = "ACTION_ALREADY_DONE: ปุ่ม '$normKey' ถูกกดแล้ว ${sameKeyCount}x ในคำสั่งนี้ และได้ส่งเฟรมหน้าจอล่าสุดแล้ว หยุดการกระทำตอนนี้และรอคำสั่งใหม่จากผู้ใช้"
                    )
                }
            }

            "swipe_screen" -> {
                val multiScrollIntent = hasMultiScrollIntent(currentTurnText)
                val maxAllowed = when {
                    explicitCount != null -> explicitCount.coerceIn(1, 10)
                    multiStepIntent -> 24
                    multiScrollIntent -> 12
                    else -> 4
                }
                val sameDirCount = actionsInTurn
                    .filter { it.toolName == "swipe_screen" && it.argKey == normKey }
                    .sumOf { it.cost.coerceAtLeast(1) }
                if (sameDirCount >= maxAllowed) {
                    return Decision(
                        allowed = false,
                        blockReason = "ACTION_ALREADY_DONE: เลื่อนหน้าจอไปทาง '$normKey' ครบ $sameDirCount ครั้งตามคำสั่งนี้แล้ว และได้ส่งหน้าจอล่าสุดแล้ว หยุดเลื่อนตอนนี้และรอคำสั่งผู้ใช้"
                    )
                }
            }

            "tap_xy", "double_tap" -> {
                if (xNorm >= 0 && yNorm >= 0) {
                    val maxAllowed = when {
                        multiStepIntent -> (explicitCount ?: 12).coerceIn(1, 20)
                        else -> (explicitCount ?: 1).coerceIn(1, 3)
                    }
                    val nearCount = actionsInTurn.count { prev ->
                        prev.toolName == toolName &&
                            prev.packageName == normPkg &&
                            prev.xNorm >= 0 && prev.yNorm >= 0 &&
                            kotlin.math.abs(prev.xNorm - xNorm) + kotlin.math.abs(prev.yNorm - yNorm) <= 75
                    }
                    if (nearCount >= maxAllowed) {
                        return Decision(
                            allowed = false,
                            blockReason = "ACTION_ALREADY_DONE: จุดบริเวณ ($xNorm,$yNorm) บนหน้าจอนี้ถูกแตะแล้ว ห้ามแตะซ้ำจุดเดิม — รอคำสั่งผู้ใช้"
                        )
                    }
                }
            }

            "tap_element" -> {
                val isKeypadApp = normPkg.contains("calculator") || normPkg.contains("kalkulator") ||
                    normPkg.contains("dialer") || normPkg.contains("phone")
                val maxAllowed = when {
                    explicitCount != null -> explicitCount.coerceIn(1, 12)
                    multiStepIntent -> 12
                    isKeypadApp -> 4
                    else -> 1
                }
                val lastTap = actionsInTurn.lastOrNull { it.toolName == "tap_element" }
                val backToBackSameTarget = lastTap != null &&
                    lastTap.packageName == normPkg &&
                    lastTap.argKey == normKey && normKey.isNotEmpty()
                val sameTargetCount = actionsInTurn.count { prev ->
                    prev.toolName == "tap_element" &&
                        prev.packageName == normPkg &&
                        prev.argKey == normKey && normKey.isNotEmpty()
                }
                if ((isKeypadApp && sameTargetCount >= maxAllowed) ||
                    (!isKeypadApp && explicitCount == null && !multiStepIntent && backToBackSameTarget) ||
                    (!isKeypadApp && (explicitCount != null || multiStepIntent) && sameTargetCount >= maxAllowed)
                ) {
                    return Decision(
                        allowed = false,
                        blockReason = "ACTION_ALREADY_DONE: องค์ประกอบนั้นถูกแตะแล้วในคำสั่งนี้ รอคำสั่งถัดไปจากผู้ใช้"
                    )
                }
            }

            "open_app", "deep_action" -> {
                val sameCount = actionsInTurn.count { it.toolName == toolName && it.argKey == normKey && normKey.isNotEmpty() }
                if (sameCount >= 1) {
                    return Decision(
                        allowed = false,
                        blockReason = "ACTION_ALREADY_DONE: '$normKey' ถูกเรียกแล้วในคำสั่งนี้"
                    )
                }
            }

            "device_control" -> {
                val repeatableCtrl = normKey in setOf(
                    "volume_up", "volume_down", "brightness_up", "brightness_down",
                    "media_next", "media_previous"
                )
                val maxAllowed = if (repeatableCtrl) {
                    when {
                        multiStepIntent -> (explicitCount ?: 12).coerceIn(1, 20)
                        explicitCount != null -> explicitCount.coerceIn(1, 4)
                        else -> 1
                    }
                } else 1
                val sameCount = actionsInTurn.count { it.toolName == "device_control" && it.argKey == normKey }
                if (sameCount >= maxAllowed) {
                    return Decision(
                        allowed = false,
                        blockReason = "ACTION_ALREADY_DONE: คำสั่งควบคุม '$normKey' ถูกเรียกแล้วในคำสั่งนี้"
                    )
                }
            }

            "inspect_screen" -> {
                val last = actionsInTurn.lastOrNull()
                if (last != null && last.toolName == "inspect_screen" && last.packageName == normPkg && (nowMs - last.atMs) < 3_000L) {
                    return Decision(
                        allowed = false,
                        blockReason = "INSPECT_CACHED"
                    )
                }
            }
        }

        actionsInTurn.add(
            RecordedAction(
                toolName = toolName,
                packageName = normPkg,
                argKey = normKey,
                xNorm = xNorm,
                yNorm = yNorm,
                atMs = nowMs,
                cost = if (toolName == "swipe_screen") cost.coerceAtLeast(1) else 1
            )
        )
        return@synchronized Decision(allowed = true)
    }

    fun explicitRepeatCountOrNull(): Int? = synchronized(lock) {
        extractExplicitRepeatCount(currentTurnText)
    }

    fun isContinuousScrollTurn(): Boolean = synchronized(lock) {
        val text = currentTurnText
        hasMultiStepIntent(text) || hasMultiScrollIntent(text)
    }

    fun isExplicitSessionStopTurn(): Boolean = synchronized(lock) {
        LiveSpeechPolicy.parseStopListeningCommand(currentTurnText) != null
    }

    private fun extractExplicitRepeatCount(raw: String): Int? {
        val clean = raw.lowercase(Locale.ROOT)
        Regex("\\b(\\d{1,2})\\s*(?:kali|x)\\b").find(clean)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.coerceIn(1, 10)
        }
        Regex("(\\d{1,2})\\s*(?:ครั้ง|รอบ)").find(clean)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.coerceIn(1, 10)
        }
        return when {
            Regex("\\bdua\\s+kali\\b").containsMatchIn(clean) -> 2
            Regex("\\btiga\\s+kali\\b").containsMatchIn(clean) -> 3
            Regex("\\bempat\\s+kali\\b").containsMatchIn(clean) -> 4
            Regex("\\blima\\s+kali\\b").containsMatchIn(clean) -> 5
            Regex("สอง\\s*ครั้ง").containsMatchIn(clean) -> 2
            Regex("สาม\\s*ครั้ง").containsMatchIn(clean) -> 3
            Regex("สี่\\s*ครั้ง").containsMatchIn(clean) -> 4
            Regex("ห้า\\s*ครั้ง").containsMatchIn(clean) -> 5
            else -> null
        }
    }

    fun isMultiStepTurnActive(): Boolean = synchronized(lock) {
        hasMultiStepIntent(currentTurnText)
    }

    private fun hasMultiStepIntent(raw: String): Boolean {
        val clean = raw.lowercase(Locale.ROOT)
        return Regex(
            "(ทีละ|ทุก\\s*(?:อัน|รายการ|โฟลเดอร์|แฟ้ม|ไฟล์|หน้า|แอป|ครั้ง|ขั้น|ตอน|รอบ|จุด|อย่าง)|ทั้งหมด|ทั้งสิ้น|จนครบ|จนเสร็จ|จนกว่าจะ|จนกว่าจะเจอ|จนเจอ|จนสุด|จนถึง|ไปเรื่อย|เรื่อยๆ|เรื่อย ๆ|ต่อเนื่อง|ต่อไป|ทำต่อ|ไปต่อ|อย่าหยุด|ไม่ต้องหยุด|วนซ้ำ|ซ้ำๆ|หลาย\\s*(?:ขั้น|อัน|รายการ|รอบ|ครั้ง|โฟลเดอร์|หน้า)|เป็นชุด|ตามลำดับ|แต่ละ|ทุกๆ|ไล่|ค้นหา.{0,12}(?:ทีละ|ทั้งหมด|ทุก|ให้ครบ)|ทำ.{0,10}ให้ครบ|ครบทุก|ยาวๆ|ยาว ๆ|" +
                "semua|setiap|satu\\s+per\\s+satu|sampai\\s+(?:selesai|ketemu|habis|akhir|bawah|atas)|terus(?:\\s+mencari)?|berulang|jangan\\s+berhenti|" +
                "each|every|one\\s+by\\s+one|step\\s+by\\s+step|all\\s+(?:folders|files|items|of)|until\\s+(?:done|found|complete|the\\s+end|bottom|top)|keep\\s+(?:going|scrolling)|continuous|continuously|repeatedly|scroll\\s+(?:all|down|up)\\s+until|do\\s+not\\s+stop|don'?t\\s+stop|more|loop)"
        ).containsMatchIn(clean)
    }

    private fun hasMultiScrollIntent(raw: String): Boolean {
        if (hasMultiStepIntent(raw)) return true
        val clean = raw.lowercase(Locale.ROOT)
        return Regex("\\b(terus|sampai\\s+(?:bawah|atas|ketemu|akhir)|termurah|paling\\s+murah|bandingkan|cari\\s+harga|semua|keep\\s+scrolling|scroll\\s+(?:down|up)\\s+until|until\\s+(?:bottom|top|end|found))\\b|" +
            "(จนกว่าจะเจอ|จนเจอ|จนสุด|จนถึงด้าน|จนกว่าจะถึง|จนถึงล่าง|จนถึงบน|ถูกที่สุด|ราคาถูก|เปรียบเทียบ|หาทั้งหมด|ทั้งหมด|ต่อไปเรื่อย|เรื่อยๆ|เรื่อย ๆ|ไปเรื่อย)")
            .containsMatchIn(clean)
    }
}
