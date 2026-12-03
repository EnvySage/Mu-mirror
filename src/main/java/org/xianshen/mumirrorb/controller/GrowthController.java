package org.xianshen.mumirrorb.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.config.GrowthProperties;
import org.xianshen.mumirrorb.pojo.DTO.GrowthAdjustmentDTO;
import org.xianshen.mumirrorb.pojo.R;
import org.xianshen.mumirrorb.pojo.VO.GrowthOverviewVO;
import org.xianshen.mumirrorb.service.GrowthService;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/growth")
@RequiredArgsConstructor
public class GrowthController {
    private final GrowthService growth;
    private final ObjectMapper json;

    private UUID user() {
        return UUID.fromString((String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
    }

    @GetMapping
    public R<GrowthOverviewVO> overview() {
        return R.ok("查询成功", growth.overview(user()));
    }

    @GetMapping("/axes")
    public R<Map<String, Object>> axes() {
        return R.ok("查询成功", definition(user()));
    }

    @GetMapping("/entries")
    public R<List<?>> entries() {
        return R.ok("查询成功", growth.entries(user()));
    }

    @PutMapping("/axes")
    public R<Map<String, Object>> updateAxes(@RequestBody Map<String, Object> body) {
        if (!(body.get("version") instanceof Number version)) {
            throw new BusinessException(400, "缺少五维定义版本");
        }
        var axes = json.convertValue(body.get("axes"), new TypeReference<List<GrowthProperties.Axis>>() {});
        UUID userId = user();
        growth.updateAxes(userId, version.longValue(), axes);
        return R.ok("维度已更新", definition(userId));
    }

    @PostMapping("/manual")
    public R<GrowthOverviewVO> manual(@Valid @RequestBody GrowthAdjustmentDTO dto) {
        return R.ok("成长已记录", growth.adjustManual(user(), dto));
    }

    private Map<String, Object> definition(UUID userId) {
        var overview = growth.overview(userId);
        return Map.of("version", overview.getAxesVersion(), "configured", overview.isAxesConfigured(),
                "locked", growth.axesLocked(userId), "axes", growth.axes(userId), "config", overview.getConfig());
    }
}
