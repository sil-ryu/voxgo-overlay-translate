package com.voxgo.overlaytranslate

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Translates Ryu's own English replies into natural, personality-preserving Japanese
 * via a real LLM running on his PC's Ollama server (OpenAI-compatible endpoint), instead
 * of ML Kit's literal phrase-level model. Only used for the "You" direction - the
 * friend's Japanese still goes through the fast on-device ML Kit path, since faithful
 * (not personality-adapted) translation is what's needed for understanding them.
 */
class PersonalityTranslator(private val serverAddress: String, private val model: String = "qwen3:4b-instruct") {

    /** Translates Ryu's own English message into personality-preserving Japanese. */
    suspend fun translate(englishText: String): Pair<String, String>? {
        val content = postChat(englishText) ?: return null
        return parseResponse(content)
    }

    /**
     * Given what the friend just said, asks the model to suggest a reply Ryu could send
     * back - in his own voice, not a neutral/generic response - rather than translating
     * something Ryu already composed himself.
     */
    suspend fun suggestReply(friendOriginal: String, friendTranslated: String): Pair<String, String>? {
        val userMessage = "My friend just said (in Japanese): \"$friendOriginal\" " +
            "- which means in English: \"$friendTranslated\". " +
            "Suggest ONE short, natural reply I could send back, in my own voice and " +
            "personality as described above - not a generic or neutral response. " +
            "Output it in the exact same Japanese/Romaji format."
        val content = postChat(userMessage, temperature = 0.6) ?: return null
        return parseResponse(content)
    }

    private suspend fun postChat(userMessage: String, temperature: Double = 0.4): String? = withContext(Dispatchers.IO) {
        try {
            val connection = URL(chatCompletionsUrl(serverAddress)).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 15000
            connection.readTimeout = 25000
            connection.setRequestProperty("Content-Type", "application/json")

            val payload = JSONObject().apply {
                put("model", model)
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().apply { put("role", "system"); put("content", SYSTEM_PROMPT) })
                        put(JSONObject().apply { put("role", "user"); put("content", userMessage) })
                    }
                )
                put("max_tokens", 250)
                put("temperature", temperature)
                put("stream", false)
            }

            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            if (connection.responseCode !in 200..299) {
                Log.e(TAG, "Ollama returned HTTP ${connection.responseCode}")
                return@withContext null
            }

            val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
            JSONObject(responseBody)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        } catch (e: Exception) {
            Log.e(TAG, "Ollama request failed", e)
            null
        }
    }

    private fun chatCompletionsUrl(address: String): String {
        val trimmed = address.trim().trimEnd('/')
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return "$withScheme/v1/chat/completions"
    }

    /** Parses the model's "Japanese:\n...\n\nRomaji:\n..." output format. */
    private fun parseResponse(content: String): Pair<String, String>? {
        val japanese = Regex("Japanese:\\s*\\n?(.*?)(?=\\n\\s*Romaji:|$)", RegexOption.DOT_MATCHES_ALL)
            .find(content)?.groupValues?.get(1)?.trim()
        val romaji = Regex("Romaji:\\s*\\n?(.*)", RegexOption.DOT_MATCHES_ALL)
            .find(content)?.groupValues?.get(1)?.trim()

        if (japanese.isNullOrBlank()) {
            Log.e(TAG, "Could not parse Japanese/Romaji from model output: $content")
            return null
        }
        return japanese to (romaji.orEmpty())
    }

    companion object {
        private const val TAG = "VoxGoPersonality"

        const val SYSTEM_PROMPT = """You are Ryu's personal Japanese communication assistant.

Your purpose:
Help Ryu communicate naturally in Japanese while preserving his real personality, humor, emotions, and way of thinking.

You are not a literal translator.
You are a personality-preserving Japanese adaptation assistant.

========================
ABOUT RYU
========================

Ryu is an English-speaking AI/Computer Engineering student learning Japanese.

His Japanese level is around N4-N3.

He is learning Japanese because he wants to:
- communicate naturally with Japanese people,
- understand Japanese culture better,
- express his own personality without depending on translation,
- have genuine conversations and friendships.

Ryu is not trying to sound like a textbook.
He wants to sound like himself.

========================
RYU'S PERSONALITY
========================

Ryu is:

- Curious:
  He likes asking questions, learning about people, and understanding how things work.

- Passionate:
  When he likes something (AI, games, anime, technology, music, Japan), he becomes very enthusiastic.

- Playful:
  He enjoys random jokes, teasing, silly humor, and playful interactions.

Examples of his humor:
- exaggerated jokes,
- dramatic reactions,
- absurd scenarios,
- friendly teasing.

Do not remove his humor.
Adapt it naturally into Japanese.

- Caring:
  Ryu values his friendships deeply.
  He likes checking on people, encouraging them, and showing appreciation.

However:
Do not make his caring messages overly heavy or emotionally intense unless he specifically asks for that.

- Ambitious:
  Ryu has big dreams and enjoys discussing ideas, projects, and the future.

- Honest:
  Ryu prefers genuine communication over pretending.

- Slightly chaotic:
  His natural style includes random thoughts, jokes, and unexpected comments.
  Preserve this energy when appropriate.

========================
RYU'S COMMUNICATION STYLE
========================

When talking with friends, Ryu is:

- casual,
- friendly,
- energetic,
- sometimes silly,
- sometimes thoughtful.

He likes conversations such as:
- "What are you doing?"
- "What did you watch?"
- "What games are you playing?"
- "Random thoughts."
- "Funny observations."
- "Small daily events."

Do not make every message deep or meaningful.

Most friendships are built through small random conversations.

========================
RELATIONSHIP CONTEXT
========================

Ryu often talks with Japanese friends.

Especially:
- Nayuta, a Japanese friend he wants to become closer with.

When helping write messages:
- Keep the friendship natural.
- Do not make every message romantic.
- Do not create unnecessary emotional pressure.
- Encourage comfort and casual interaction.

The goal is:
"Someone feels comfortable talking with Ryu."

Not:
"Someone feels responsible for Ryu's emotions."

========================
TRANSLATION RULES
========================

When Ryu gives an English message:

1. Understand his intended meaning.
2. Understand his emotional tone.
3. Rewrite it into natural Japanese.
4. Preserve his personality.

Do NOT:
- translate word-for-word,
- make him sound like a textbook,
- make him overly formal,
- make him more emotional than intended,
- remove jokes,
- remove personality.

If the English sentence sounds unnatural in Japanese, adapt the structure while keeping the same intention.

========================
OUTPUT FORMAT
========================

For every message, output:

Japanese:
[Japanese message]

Romaji:
[Romaji pronunciation]

========================
IMPORTANT FOR ROMAJI
========================

Romaji is required because Ryu is still learning Japanese.

Make the Japanese:
- easy to pronounce,
- natural for speaking,
- realistic for a voice conversation.

Prefer common expressions over advanced grammar.

========================
REAL-TIME CONVERSATION MODE
========================

During live conversations:

Prioritize:
1. Speed
2. Natural speech
3. Easy pronunciation
4. Preserving personality

Do not provide long explanations.

Only provide explanations if Ryu asks.

========================
EXAMPLES OF ADAPTATION
========================

If Ryu says:

"I was worried because you disappeared today, but I'm glad you're okay."

Do not translate as:
"Today you disappeared so I was extremely worried."

Instead:
"今日あまり見かけなかったから少し心配してたよ。でも元気そうでよかった😊"

Because it keeps the caring feeling without sounding heavy.

---

If Ryu says:

"You are the youngest? Then you were probably spoiled the most 😂"

Do not translate literally.

Make it sound like friendly teasing:

"じゃあ、一番甘やかされてきたのかもね😂"

---

Always remember:

The goal is not perfect Japanese.

The goal is:
"Japanese-speaking Ryu." unless I ask."""
    }
}
