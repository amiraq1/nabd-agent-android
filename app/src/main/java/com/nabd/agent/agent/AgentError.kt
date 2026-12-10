package com.nabd.agent.agent

/**
 * Domain error for model-provider failures.
 *
 * The provider's response body is deliberately absent: it routinely echoes request ids, org
 * names and fragments of the prompt, so it must never reach a message that can be displayed.
 */
sealed class AgentError(val arabicMessage: String) {

    data class Http(val code: Int) : AgentError(
        when (code) {
            401, 403 -> "المفتاح غير صالح أو لا يملك صلاحية."
            404 -> "عنوان الخدمة أو اسم النموذج غير صحيح."
            429 -> "تجاوزت حد الطلبات. انتظر قليلاً ثم أعد المحاولة."
            in 500..599 -> "الخدمة متوقفة مؤقتاً. أعد المحاولة لاحقاً."
            else -> "رفض المزوّد الطلب (HTTP $code)."
        }
    )

    data object Network : AgentError("تعذّر الاتصال بالشبكة. تحقق من الاتصال وأعد المحاولة.")

    data object Protocol : AgentError("استجابة المزوّد غير صالحة أو غير مكتملة.")
}

class AgentException(
    val error: AgentError,
    cause: Throwable? = null
) : RuntimeException(error.arabicMessage, cause)
