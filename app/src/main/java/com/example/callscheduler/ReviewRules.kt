package com.example.callscheduler

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

object ReviewRules {
    val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
        .withResolverStyle(ResolverStyle.STRICT)

    fun parseStart(text: String, zone: ZoneId): Long? = runCatching {
        LocalDateTime.parse(text.trim(), dateFormat).atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()

    fun eventTimeError(start: Long?, end: Long?): String? = when {
        start == null -> "시작 날짜와 시간을 먼저 입력해 주세요."
        end != null && end <= start -> "종료 시간은 시작 시간보다 늦어야 합니다."
        else -> null
    }

    fun mayStartMonitoringAtBoot(optedIn: Boolean, hasKey: Boolean, deviceSdk: Int, targetSdk: Int): Boolean =
        optedIn && hasKey && !(deviceSdk >= 35 && targetSdk >= 35)
}
