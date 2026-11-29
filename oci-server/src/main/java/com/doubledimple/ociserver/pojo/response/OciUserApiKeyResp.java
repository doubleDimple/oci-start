package com.doubledimple.ociserver.pojo.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.Date;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OciUserApiKeyResp {

    private String tenantId;
    private String userId;
    private boolean currentPanelUser;
    private String currentPanelFingerprint;
    private boolean canDelete;
    private int totalCount;
    @Builder.Default
    private List<ApiKeyItem> keys = Collections.emptyList();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ApiKeyItem {
        private String keyId;
        private String fingerprint;
        private String lifecycleState;
        private Long inactiveStatus;
        private Date timeCreated;
        private boolean currentInUse;
        private boolean deletable;
    }
}
