package com.multitenant.api.model;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConfigChangeHistory {
    private Long historyId;
    private Long configId;
    private String changeType;
    private String beforeValue;
    private String afterValue;
    private String changedBy;
    private LocalDateTime changedAt;
}
