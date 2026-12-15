package com.liche.qqagent.memory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 记忆周报（2026-12-15 加）。
 *
 * <p>一周一次：体检数字 + 本周变更 + 整理建议（LLM 提的语义合并/画像晋升）。先干跑（{@code DRY_RUN}）
 * 看格式，确认后定时投递（{@code DELIVERED}）；建议经确认再应用（{@code appliedAt}）。
 */
@Entity
@Table(name = "memory_weekly_report", indexes = {
        @Index(name = "idx_weekly_report_user_time", columnList = "user_id, created_at")
})
@Getter
@Setter
@NoArgsConstructor
public class MemoryWeeklyReport {

    public static final String KIND_DRY_RUN = "DRY_RUN";
    public static final String KIND_DELIVERED = "DELIVERED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", length = 128, nullable = false)
    private String userId;

    @Column(length = 16, nullable = false)
    private String kind = KIND_DRY_RUN;

    @Column(length = 4000)
    private String summary;

    @Column(name = "report_json", columnDefinition = "text")
    private String reportJson;

    @Column(nullable = false)
    private boolean delivered;

    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    @Column(name = "applied_at")
    private LocalDateTime appliedAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
