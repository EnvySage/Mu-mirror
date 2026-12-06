package org.xianshen.mumirrorb.pojo.DTO;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * 对话请求 DTO（设计文档 6.6）
 *
 * <p>sessionId 可空：为空则创建新会话（标题取本次提问截断）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "对话请求")
public class ChatRequestDTO {

    @NotBlank(message = "提问内容不能为空")
    @Schema(description = "用户提问", example = "我最近一周学了什么")
    private String question;

    @Schema(description = "会话ID（可空：为空创建新会话）",
            example = "550e8400-e29b-41d4-a716-446655440000")
    private UUID sessionId;

    @Schema(description = "客户端请求幂等ID；重连/重试沿用，用户主动再次提问需生成新值")
    private UUID requestId;

    /** Frontend quick entry: record | ledger | discipline. */
    @Schema(description = "快捷入口模式（可空）", example = "discipline")
    private String quickAction;
}
