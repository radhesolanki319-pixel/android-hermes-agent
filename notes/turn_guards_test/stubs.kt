package com.hermes.agent.providers

/** Test ke liye stub — asal OpenAiClientException ka chhota roop. */
class OpenAiClientException(
    val statusCode: Int,
    message: String
) : Exception(message)

/** Test ke liye stub — asal UsageDto ka chhota roop. */
data class UsageDto(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null
)
