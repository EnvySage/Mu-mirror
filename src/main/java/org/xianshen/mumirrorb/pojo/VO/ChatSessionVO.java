package org.xianshen.mumirrorb.pojo.VO;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 会话视图对象（前端会话列表/历史渲染，设计文档 6.6 / 8.5）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "会话视图对象")
public class ChatSessionVO {

    @Schema(description = "会话ID", example = "550e8400-e29b-41d4-a716-446655440000")
    private UUID id;

    @Schema(description = "会话标题", example = "我最近在忙什么")
    private String title;

    private java.time.LocalDate dayKey;

    private String timezone;

    private ChatDaySummaryVO daySummary;

    @Schema(description = "历史消息（仅 GET /mirror/sessions/{id} 返回；列表接口为 null）")
    private List<MessageVO> messages;

    @Schema(description = "会话内关联的持久化操作卡")
    private List<ActionProposalVO> actions;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "Asia/Shanghai")
    @Schema(description = "创建时间")
    private OffsetDateTime createdAt;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "Asia/Shanghai")
    @Schema(description = "更新时间（会话列表排序键）")
    private OffsetDateTime updatedAt;

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class ChatDaySummaryVO {
        private java.time.LocalDate sourceDate;
        private String summary;
        private String sourceHash;
        private String state;
    }

    /**
     * 单条消息（含来源追溯）
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @Schema(description = "对话消息")
    public static class MessageVO {

        @Schema(description = "消息ID", example = "1")
        private Long id;

        @Schema(description = "回复对应的对话运行编号，旧消息可能为空")
        private UUID runId;

        @Schema(description = "角色", example = "assistant", allowableValues = {"user", "assistant"})
        private String role;

        @Schema(description = "消息内容")
        private String content;

        /**
         * 来源追溯（仅 assistant 消息）：[{record_id, quote, date}]
         */
        @Schema(description = "来源追溯（assistant 消息）",
                example = "[{\"record_id\":1,\"quote\":\"...\",\"date\":\"2026-09-03\"}]")
        private List<Map<String, Object>> sources;

        @Schema(description = "用过的工具（assistant 消息，历史回放工具轨迹芯片）",
                example = "[{\"tool\":\"find_item\",\"summary\":\"4个文件\"}]")
        private List<Map<String, Object>> toolsUsed;

        @Schema(description = "对话文件卡（assistant 消息，历史回放文件卡与 [Fn] 行内芯片）")
        private List<Map<String, Object>> vaultRefs;

        @Schema(description = "本轮创建记录回执卡（不会伪装成AI来源）")
        private List<Map<String, Object>> createdRecords;

        @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "Asia/Shanghai")
        @Schema(description = "创建时间")
        private OffsetDateTime createdAt;
    }
}
