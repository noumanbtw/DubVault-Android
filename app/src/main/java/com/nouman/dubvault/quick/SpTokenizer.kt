package com.nouman.dubvault.quick

import org.json.JSONObject
import java.io.File

/**
 * Pure-Kotlin SentencePiece **Unigram** tokenizer for the Opus-MT models,
 * reading the HuggingFace `tokenizer.json` (the same file transformers.js
 * uses). This is a direct port of the algorithm that was validated on the
 * DubVault build machine against sentencepiece + vocab.json: piece
 * segmentation matched the reference on every test sentence, and the ids
 * are the model's own ids (tokenizer.json and vocab.json agree).
 *
 * Pipeline (mirrors tokenizer.json exactly):
 *  - normalizer: identity, plus three tiny, documented robustness maps for
 *    characters Whisper likes to emit that the SPM normalizer folds:
 *    … -> ..., ‘’ -> ', “” -> "
 *  - pre-tokenizer: WhitespaceSplit, then Metaspace (▁ prefix per word)
 *  - model: Unigram Viterbi over the vocab scores; an unmatched character
 *    becomes <unk> with score (minScore - 10), as in HF tokenizers
 *  - post-processor: append </s> (id 0)
 * Decoding is Metaspace: join pieces, ▁ -> space, trim.
 */
class SpTokenizer(tokenizerJson: File) {

    private val pieces: Array<String>
    private val scores: FloatArray
    private val unkId: Int
    private val padId: Int
    private val minScore: Float
    private val byFirst: HashMap<Char, MutableList<Int>> = HashMap()

    /** eos is always id 0 in these models; exposed for the translator. */
    val eosId: Int = 0

    init {
        val root = JSONObject(tokenizerJson.readText(Charsets.UTF_8))
        val model = root.getJSONObject("model")
        val vocab = model.getJSONArray("vocab")
        pieces = Array(vocab.length()) { "" }
        scores = FloatArray(vocab.length())
        var min = Float.MAX_VALUE
        for (i in 0 until vocab.length()) {
            val pair = vocab.getJSONArray(i)
            val piece = pair.getString(0)
            val score = pair.getDouble(1).toFloat()
            pieces[i] = piece
            scores[i] = score
            if (piece != "</s>" && piece != "<unk>" && piece != "<pad>" && score < min) min = score
        }
        minScore = min
        var unk = 1
        var pad = pieces.size - 1
        val added = root.getJSONArray("added_tokens")
        for (i in 0 until added.length()) {
            val a = added.getJSONObject(i)
            when (a.getString("content")) {
                "<unk>" -> unk = a.getInt("id")
                "<pad>" -> pad = a.getInt("id")
            }
        }
        unkId = unk
        padId = pad
        for (i in pieces.indices) {
            val p = pieces[i]
            if (p.isNotEmpty()) byFirst.getOrPut(p[0]) { mutableListOf() }.add(i)
        }
    }

    /** decoder_start_token_id for Marian = the <pad> id (61949/65000 …). */
    fun decoderStartId(): Int = padId

    private fun normalize(text: String): String {
        var t = text
        if (t.indexOfAny(charArrayOf('…', '‘', '’', '“', '”')) >= 0) {
            t = t.replace("…", "...")
                .replace('‘', '\'').replace('’', '\'')
                .replace('“', '"').replace('”', '"')
        }
        return t
    }

    fun encode(text: String): LongArray {
        val ids = ArrayList<Long>()
        for (word in normalize(text).split(Regex("\\s+"))) {
            if (word.isEmpty()) continue
            encodeChunk("▁" + word, ids)
        }
        ids.add(eosId.toLong())
        return ids.toLongArray()
    }

    private fun encodeChunk(chunk: String, out: ArrayList<Long>) {
        val n = chunk.length
        val neg = -1e30f
        val best = FloatArray(n + 1) { neg }
        val backPos = IntArray(n + 1) { -1 }
        val backId = IntArray(n + 1) { -1 }
        best[0] = 0f
        for (pos in 0 until n) {
            if (best[pos] == neg) continue
            var matched = false
            val cands = byFirst[chunk[pos]]
            if (cands != null) {
                for (pid in cands) {
                    val piece = pieces[pid]
                    val len = piece.length
                    if (len > 0 && pos + len <= n && chunk.startsWith(piece, pos)) {
                        matched = true
                        val sc = best[pos] + scores[pid]
                        if (sc > best[pos + len]) {
                            best[pos + len] = sc
                            backPos[pos + len] = pos
                            backId[pos + len] = pid
                        }
                    }
                }
            }
            if (!matched) {
                val sc = best[pos] + (minScore - 10f)
                if (sc > best[pos + 1]) {
                    best[pos + 1] = sc
                    backPos[pos + 1] = pos
                    backId[pos + 1] = unkId
                }
            }
        }
        val rev = ArrayList<Int>()
        var pos = n
        while (pos > 0) {
            val pid = backId[pos]
            if (pid < 0) break // cannot happen for reachable lattices
            rev.add(pid)
            pos = backPos[pos]
        }
        rev.reverse()
        for (id in rev) out.add(id.toLong())
    }

    fun decode(ids: List<Long>): String {
        val sb = StringBuilder()
        for (id in ids) {
            val i = id.toInt()
            if (i == eosId || i == padId) continue
            if (i in pieces.indices) sb.append(pieces[i])
        }
        return sb.toString().replace('▁', ' ').trim()
    }
}
