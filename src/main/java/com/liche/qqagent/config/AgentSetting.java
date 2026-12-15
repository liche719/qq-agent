package com.liche.qqagent.config;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 运行时设置的一行覆盖值（2026-12-15，DDL 见 {@code deploy/postgres/V34__agent_setting.sql}）。
 *
 * <p>没有行 = 用 {@code application.yml} / 环境变量里的默认值；传 null 删除该行 = 恢复默认。
 */
@Entity
@Table(name = "agent_setting")
@Getter
@Setter
@NoArgsConstructor
public class AgentSetting {

    @Id
    @Column(name = "setting_key", length = 64)
    private String settingKey;

    @Column(name = "setting_value", columnDefinition = "text")
    private String settingValue;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
