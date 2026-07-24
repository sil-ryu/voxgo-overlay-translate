package com.voxgo.overlaytranslate

import com.atilika.kuromoji.ipadic.Tokenizer

/**
 * Converts Japanese text (kanji/kana) to romaji using Kuromoji's morphological
 * analysis for readings, then a Hepburn kana->romaji table. Runs fully offline.
 */
object RomajiConverter {

    private val tokenizer: Tokenizer by lazy { Tokenizer() }

    fun warmUp() {
        // First tokenize() call loads the bundled dictionary (can take ~1s); do it
        // once eagerly off the hot path instead of stalling the first real sentence.
        runCatching { tokenizer.tokenize("準備") }
    }

    fun toRomaji(japaneseText: String): String {
        if (japaneseText.isBlank()) return ""
        val tokens = tokenizer.tokenize(japaneseText)
        val parts = tokens.map { token ->
            val reading = token.reading?.takeIf { it != "*" && it.isNotBlank() } ?: token.surface
            kanaToRomaji(reading)
        }
        return parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    private val KANA_MAP: Map<String, String> = buildMap {
        val base = listOf(
            "ア" to "a", "イ" to "i", "ウ" to "u", "エ" to "e", "オ" to "o",
            "カ" to "ka", "キ" to "ki", "ク" to "ku", "ケ" to "ke", "コ" to "ko",
            "ガ" to "ga", "ギ" to "gi", "グ" to "gu", "ゲ" to "ge", "ゴ" to "go",
            "サ" to "sa", "シ" to "shi", "ス" to "su", "セ" to "se", "ソ" to "so",
            "ザ" to "za", "ジ" to "ji", "ズ" to "zu", "ゼ" to "ze", "ゾ" to "zo",
            "タ" to "ta", "チ" to "chi", "ツ" to "tsu", "テ" to "te", "ト" to "to",
            "ダ" to "da", "ヂ" to "ji", "ヅ" to "zu", "デ" to "de", "ド" to "do",
            "ナ" to "na", "ニ" to "ni", "ヌ" to "nu", "ネ" to "ne", "ノ" to "no",
            "ハ" to "ha", "ヒ" to "hi", "フ" to "fu", "ヘ" to "he", "ホ" to "ho",
            "バ" to "ba", "ビ" to "bi", "ブ" to "bu", "ベ" to "be", "ボ" to "bo",
            "パ" to "pa", "ピ" to "pi", "プ" to "pu", "ペ" to "pe", "ポ" to "po",
            "マ" to "ma", "ミ" to "mi", "ム" to "mu", "メ" to "me", "モ" to "mo",
            "ヤ" to "ya", "ユ" to "yu", "ヨ" to "yo",
            "ラ" to "ra", "リ" to "ri", "ル" to "ru", "レ" to "re", "ロ" to "ro",
            "ワ" to "wa", "ヲ" to "wo", "ン" to "n",
            "キャ" to "kya", "キュ" to "kyu", "キョ" to "kyo",
            "シャ" to "sha", "シュ" to "shu", "ショ" to "sho",
            "チャ" to "cha", "チュ" to "chu", "チョ" to "cho",
            "ニャ" to "nya", "ニュ" to "nyu", "ニョ" to "nyo",
            "ヒャ" to "hya", "ヒュ" to "hyu", "ヒョ" to "hyo",
            "ミャ" to "mya", "ミュ" to "myu", "ミョ" to "myo",
            "リャ" to "rya", "リュ" to "ryu", "リョ" to "ryo",
            "ギャ" to "gya", "ギュ" to "gyu", "ギョ" to "gyo",
            "ジャ" to "ja", "ジュ" to "ju", "ジョ" to "jo",
            "ビャ" to "bya", "ビュ" to "byu", "ビョ" to "byo",
            "ピャ" to "pya", "ピュ" to "pyu", "ピョ" to "pyo",
            "ー" to "-", "・" to " ", "、" to ",", "。" to "."
        )
        putAll(base)
    }

    // Two-character combos must be checked before single characters.
    private val TWO_CHAR_KEYS = KANA_MAP.keys.filter { it.length == 2 }

    private fun kanaToRomaji(kana: String): String {
        val result = StringBuilder()
        var i = 0
        while (i < kana.length) {
            // Small tsu (ッ) geminates (doubles) the following consonant.
            if (kana[i] == 'ッ' && i + 1 < kana.length) {
                val next = matchAt(kana, i + 1)
                if (next.second.isNotEmpty() && next.second[0].isLetter()) {
                    result.append(next.second[0])
                }
                i += 1
                continue
            }
            val (consumed, romaji) = matchAt(kana, i)
            result.append(romaji)
            i += consumed
        }
        return result.toString()
    }

    private fun matchAt(kana: String, index: Int): Pair<Int, String> {
        if (index + 1 < kana.length) {
            val two = kana.substring(index, index + 2)
            if (two in TWO_CHAR_KEYS) return 2 to KANA_MAP.getValue(two)
        }
        val one = kana.substring(index, index + 1)
        KANA_MAP[one]?.let { return 1 to it }
        return 1 to one
    }
}
