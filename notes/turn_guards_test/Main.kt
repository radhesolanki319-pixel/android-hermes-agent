package com.hermes.agent.agent

import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.UsageDto

/**
 * TurnGuards ka test — `oracle.py` (asal Python implementations) ke
 * saath diff karke chalaya jata hai. Har line `naam: value` roop me
 * chhapti hai; oracle wahi naam wahi value chhapta hai.
 *
 * Classifier wale cases ka oracle nahi hai (asal `classify_api_error`
 * ko `hermes_cli` import chahiye) — unki ummeed asal pattern tables
 * se haath se nikali gayi hai.
 */
fun main() {
    // -- Repetition guard --
    println("rep_short: " + RepetitionGuard.isRepetitionDominated("hello world ".repeat(10)))
    val echo = "The quick brown fox jumps over the lazy dog. ".repeat(20)
    println("rep_echo: " + RepetitionGuard.isRepetitionDominated(echo))
    val varied = (1..40).joinToString(" ") { i ->
        "Sentence number $i brings a completely different fact about topic $i and river $i."
    }
    println("rep_normal: " + RepetitionGuard.isRepetitionDominated(varied))
    val batchRows = (1..40).joinToString("\n") { i ->
        "INSERT INTO users (id, name, email) VALUES ($i, 'User Number $i', 'user$i@example.com');"
    }
    println("rep_batch_runaway: " + RepetitionGuard.isRunawayRepetition(batchRows))
    println("rep_batch_dominated: " + RepetitionGuard.isRepetitionDominated(batchRows))
    val sameLine = "Error: connection reset by peer\n".repeat(100)
    println("rep_runaway: " + RepetitionGuard.isRunawayRepetition(sameLine))
    val unit200 = "Unit of exactly two hundred characters, filled with varied words and numbers 1234567890, " +
        "so the periodic scan has something real to find in this long repeating block of text here! ".take(200)
    val periodic = unit200.repeat(8)
    println("rep_periodic: " + RepetitionGuard.isRepetitionDominated(periodic))
    println("rep_periodic_len: " + periodic.length)
    // Stream watch — 16k se pehle kuch nahi, uske baad trip.
    val watch = RunawayStreamWatch()
    var tripped = false
    val bigLoop = "Error: connection reset by peer\n".repeat(600) // ~19k chars
    for (chunk in bigLoop.chunked(4000)) {
        if (watch.feed(chunk)) tripped = true
    }
    println("rep_watch_tripped: " + tripped)
    val watch2 = RunawayStreamWatch()
    var tripped2 = false
    for (chunk in varied.chunked(400)) {
        if (watch2.feed(chunk)) tripped2 = true
    }
    println("rep_watch_normal: " + tripped2)

    // -- Think scrubber --
    val s1 = StreamingThinkScrubber()
    println("think_pair: [" + s1.feed("Hello <think>secret reasoning</think> world") + s1.flush() + "]")
    val s2 = StreamingThinkScrubber()
    println("think_unterminated: [" + s2.feed("<think>reasoning here") + s2.flush() + "]")
    val s3 = StreamingThinkScrubber()
    println("think_inline: [" + s3.feed("I <think> therefore I am") + s3.flush() + "]")
    val s4 = StreamingThinkScrubber()
    val p1 = s4.feed("<th")
    val p2 = s4.feed("ink>hidden</think>visible")
    println("think_split: [" + p1 + "|" + p2 + "|" + s4.flush() + "]")
    val s5 = StreamingThinkScrubber()
    println("think_orphan: [" + s5.feed("done</think> now") + s5.flush() + "]")
    val s6 = StreamingThinkScrubber()
    println("think_cjk: [" + s6.feed("Hi <思考>reason</思考> there") + s6.flush() + "]")
    val s7 = StreamingThinkScrubber()
    println("think_multiline: [" + s7.feed("<think>\nline1\nline2\n</think>\nAnswer") + s7.flush() + "]")
    val s8 = StreamingThinkScrubber()
    println("think_case: [" + s8.feed("<THINK>reason</THINK> out") + s8.flush() + "]")
    val s9 = StreamingThinkScrubber()
    println("think_after_newline: [" + s9.feed("First line\n<think>hidden</think>\nSecond") + s9.flush() + "]")
    println("think_static: [" + StreamingThinkScrubber.stripThinkBlocks("A <thinking>x</thinking> B") + "]")

    // -- Empty-response guard --
    val g1 = EmptyResponseGuard()
    g1.recordEmptyAttempt("m", "p", "stop", UsageDto(100, 0, 100), false)
    g1.recordEmptyAttempt("m", "p", "stop", UsageDto(100, 0, 100), false)
    println("empty_det_usage: " + g1.isDeterministicEmpty())
    val g2 = EmptyResponseGuard()
    g2.recordEmptyAttempt("m", "p", "stop", null, false)
    g2.recordEmptyAttempt("m", "p", "stop", null, false)
    println("empty_det_nousage: " + g2.isDeterministicEmpty())
    val g3 = EmptyResponseGuard()
    g3.recordEmptyAttempt("m", "p", "stop", null, false)
    g3.recordEmptyAttempt("m", "p", "length", null, false)
    println("empty_diff_reason: " + g3.isDeterministicEmpty())
    val g4 = EmptyResponseGuard()
    g4.recordEmptyAttempt("m", "p", "stop", null, false)
    println("empty_one: " + g4.isDeterministicEmpty())
    val g5 = EmptyResponseGuard()
    g5.recordEmptyAttempt("m", "p", "stop", UsageDto(100, 5, 105), false)
    g5.recordEmptyAttempt("m", "p", "stop", UsageDto(100, 5, 105), false)
    println("empty_output_present: " + g5.isDeterministicEmpty())
    val g6 = EmptyResponseGuard()
    g6.recordEmptyAttempt("m", "p", "stop", null, true)
    g6.recordEmptyAttempt("m", "p", "stop", null, true)
    println("empty_observed: " + g6.isDeterministicEmpty())
    val g7 = EmptyResponseGuard()
    g7.recordEmptyAttempt("m", "p", "stop", null, false)
    g7.recordEmptyAttempt("m", "p", "stop", null, false)
    g7.resetStreak()
    g7.recordEmptyAttempt("m", "p", "stop", null, false)
    println("empty_reset: " + g7.isDeterministicEmpty())

    // -- Error classifier (Kotlin-only ummeedein) --
    fun c(e: Throwable) = ErrorClassifier.classify(e, "openrouter", "model-x").reason.name
    println("err_429: " + c(OpenAiClientException(429, "Rate limit exceeded, try again in 20s")))
    println("err_429_overloaded: " + c(OpenAiClientException(429, "The server is overloaded")))
    println("err_401: " + c(OpenAiClientException(401, "Incorrect API key provided: sk-xxx")))
    println("err_402: " + c(OpenAiClientException(402, "Payment required")))
    println("err_404_model: " + c(OpenAiClientException(404, "The model `gpt-9` does not exist")))
    println("err_400_overflow: " + c(OpenAiClientException(400, "This model's maximum context length is 128000 tokens, however you requested 200000 tokens.")))
    println("err_400_bad: " + c(OpenAiClientException(400, "Unknown parameter: 'foo'")))
    println("err_500: " + c(OpenAiClientException(500, "Internal server error")))
    println("err_timeout_msg: " + c(Exception("request timed out after 120s")))
    println("err_content: " + c(Exception("Your request was flagged by our safety systems")))
    println("err_unknown: " + c(Exception("something weird happened")))
    println("err_413: " + c(OpenAiClientException(413, "Request Entity Too Large")))
    println("err_503: " + c(OpenAiClientException(503, "Service Unavailable")))
    println("err_403_waf: " + c(OpenAiClientException(403, "Sorry, you have been blocked by Cloudflare")))
    println("err_400_role: " + c(OpenAiClientException(400, "Roles must alternate between user and assistant")))
    println("err_429_code: " + c(OpenAiClientException(429, "{\"error\": {\"code\": \"insufficient_quota\", \"message\": \"You exceeded your current quota\"}}")))
    println("err_400_tool_args: " + c(OpenAiClientException(400, "Invalid tool call arguments: not JSON")))
    println("err_conn: " + c(Exception("Connection refused: connect failed")))
}
