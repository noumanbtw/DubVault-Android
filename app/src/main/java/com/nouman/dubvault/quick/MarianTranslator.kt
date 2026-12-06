package com.nouman.dubvault.quick

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OnnxValue
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * English -> target translation with the Helsinki-NLP Opus-MT model,
 * running fully on-device in ONNX Runtime. Uses the three-file optimum
 * export (int8 encoder + q8 step-1 decoder + q8 decoder-with-past) and
 * greedy decoding.
 *
 * This exact flow — same files, same input wiring, same greedy loop —
 * was run end-to-end on the build machine under ONNX Runtime before a
 * line of Kotlin was written, and produced fluent Spanish and correct
 * Hindi for the test sentences (see TEST-REPORT.md, Phase 8B). The
 * merged-decoder export was rejected: its If/use_cache_branch graph
 * fails in current ONNX Runtime with an empty cache.
 *
 * One instance per language; create once, reuse for every segment,
 * [close] when the job is done.
 */
class MarianTranslator(modelDir: File, private val tokenizer: SpTokenizer) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val encoder: OrtSession
    private val decoderFirst: OrtSession
    private val decoderPast: OrtSession

    init {
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(4)
        encoder = env.createSession(File(modelDir, "encoder_model_int8.onnx").absolutePath, opts)
        decoderFirst = env.createSession(File(modelDir, "decoder_model_quantized.onnx").absolutePath, opts)
        decoderPast = env.createSession(File(modelDir, "decoder_with_past_model_quantized.onnx").absolutePath, opts)
        opts.close()
    }

    private fun longTensor(data: LongArray, shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    private fun argmaxLast(logits: OnnxTensor): Int {
        val buf: FloatBuffer = logits.floatBuffer
        // single decoder position: the buffer is exactly [1,1,vocab]
        val vocab = buf.remaining()
        var best = -1
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in 0 until vocab) {
            val v = buf.get(i)
            if (v > bestVal) { bestVal = v; best = i }
        }
        return best
    }

    fun translate(text: String, maxTokens: Int = 96): String {
        val srcIds = tokenizer.encode(text)
        val seqLen = srcIds.size
        val keepAlive = ArrayList<OnnxValue>()
        try {
            val inputIds = longTensor(srcIds, longArrayOf(1, seqLen.toLong()))
            val attnMask = longTensor(LongArray(seqLen) { 1L }, longArrayOf(1, seqLen.toLong()))
            keepAlive.add(inputIds); keepAlive.add(attnMask)

            val encOut = encoder.run(mapOf("input_ids" to inputIds, "attention_mask" to attnMask))
            val hidden = (encOut.get("encoder_hidden_states").orElse(null)
                ?: encOut.get(0)) as OnnxTensor
            keepAlive.add(hidden)

            // ---- step 1: plain decoder, produces the full present.* cache
            val start = longTensor(longArrayOf(tokenizer.decoderStartId().toLong()), longArrayOf(1, 1))
            keepAlive.add(start)
            val first = decoderFirst.run(
                mapOf(
                    "input_ids" to start,
                    "encoder_hidden_states" to hidden,
                    "encoder_attention_mask" to attnMask
                )
            )
            val past = HashMap<String, OnnxTensor>()
            var next = -1
            for (name in decoderFirst.outputNames) {
                val v = first.get(name).orElse(null) ?: continue
                keepAlive.add(v)
                if (name == "logits") next = argmaxLast(v as OnnxTensor)
                else if (name.startsWith("present")) {
                    past[name.replaceFirst("present", "past_key_values")] = v as OnnxTensor
                }
            }

            // ---- steps 2..n: decoder-with-past (encoder KV carried in past)
            val outIds = ArrayList<Long>()
            val pastOutNames = decoderPast.outputNames
            var steps = 0
            while (next != tokenizer.eosId && next >= 0 && steps < maxTokens) {
                outIds.add(next.toLong())
                steps++
                val cur = longTensor(longArrayOf(next.toLong()), longArrayOf(1, 1))
                keepAlive.add(cur)
                val feeds = HashMap<String, OnnxTensor>()
                feeds["input_ids"] = cur
                feeds["encoder_attention_mask"] = attnMask
                feeds.putAll(past)
                val res = decoderPast.run(feeds)
                for (name in pastOutNames) {
                    val v = res.get(name).orElse(null) ?: continue
                    keepAlive.add(v)
                    if (name == "logits") next = argmaxLast(v as OnnxTensor)
                    else if (name.startsWith("present")) {
                        past[name.replaceFirst("present", "past_key_values")] = v as OnnxTensor
                    }
                }
            }
            return tokenizer.decode(outIds)
        } finally {
            for (v in keepAlive) try { v.close() } catch (e: Exception) { /* already closed */ }
        }
    }

    override fun close() {
        try { encoder.close() } catch (e: Exception) {}
        try { decoderFirst.close() } catch (e: Exception) {}
        try { decoderPast.close() } catch (e: Exception) {}
    }
}
