package org.xianshen.mumirrorb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.config.GrowthProperties;
import org.xianshen.mumirrorb.mapper.GrowthAxisHistoryMapper;
import org.xianshen.mumirrorb.mapper.GrowthAxisMapper;
import org.xianshen.mumirrorb.mapper.GrowthEntryHistoryMapper;
import org.xianshen.mumirrorb.mapper.GrowthEntryMapper;
import org.xianshen.mumirrorb.pojo.DO.GrowthAxis;
import org.xianshen.mumirrorb.pojo.DO.GrowthEntry;
import org.xianshen.mumirrorb.pojo.DTO.GrowthAdjustmentDTO;
import org.xianshen.mumirrorb.pojo.VO.GrowthOverviewVO;
import org.xianshen.mumirrorb.service.GrowthService;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service @RequiredArgsConstructor
public class GrowthServiceImpl implements GrowthService {
 private final GrowthAxisMapper axesMapper; private final GrowthEntryMapper entriesMapper;
 private final GrowthAxisHistoryMapper axisHistoryMapper; private final GrowthEntryHistoryMapper entryHistoryMapper;
 private final GrowthProperties properties;
    @Override
    public boolean axesConfigured(UUID userId) {
        return Boolean.TRUE.equals(axesMapper.setupState(userId));
    }

    @Override
    public List<GrowthAxis> axes(UUID userId) {
        var stored = storedAxes(userId);
        return stored.isEmpty() ? properties.getDefaults().stream().map(defaultAxis -> {
            var axis = new GrowthAxis();
            axis.setUserId(userId);
            axis.setDimensionId(defaultAxis.getId());
            axis.setName(defaultAxis.getName());
            axis.setDescription(defaultAxis.getDescription());
            axis.setDefinitionVersion(1L);
            return axis;
        }).toList() : stored;
    }

    private List<GrowthAxis> storedAxes(UUID userId) {
        var rows = axesMapper.selectList(new LambdaQueryWrapper<GrowthAxis>().eq(GrowthAxis::getUserId, userId));
        if (rows == null || rows.isEmpty()) return List.of();
        var order = properties.getDefaults().stream().map(GrowthProperties.Axis::getId).toList();
        if (rows.size() != order.size() || !rows.stream().map(GrowthAxis::getDimensionId)
                .collect(Collectors.toSet()).equals(new HashSet<>(order))) {
            throw new BusinessException(409, "成长维度定义无效");
        }
        return rows.stream().sorted(Comparator.comparingInt(axis -> order.indexOf(axis.getDimensionId()))).toList();
    }

    @Override
    public long axesVersion(UUID userId) {
        return axesConfigured(userId) ? definitionVersion(axes(userId)) : 0;
    }

    private long definitionVersion(List<GrowthAxis> axes) {
        return axes.stream().mapToLong(axis -> axis.getDefinitionVersion() == null ? 1 : axis.getDefinitionVersion()).sum();
    }

    private void requireSetupForWrite(UUID userId) {
        if (!Boolean.TRUE.equals(axesMapper.lockSetup(userId))) {
            throw new BusinessException(409, "请先在镜子里设置五维");
        }
    }

 @Override public boolean axesLocked(UUID userId){return entriesMapper.selectCount(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getUserId,userId))>0;}
 @Override @Transactional public GrowthOverviewVO overview(UUID userId){List<GrowthAxis> axes=axes(userId);List<GrowthEntry> rows=entriesMapper.selectList(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getUserId,userId).orderByDesc(GrowthEntry::getCreatedAt));Map<String,Long> totals=rows.stream().collect(Collectors.groupingBy(GrowthEntry::getDimensionId,Collectors.summingLong(e->e.getPoints()==null?0:e.getPoints())));var out=new GrowthOverviewVO();out.setThresholds(properties.getStages());var cfg=new GrowthOverviewVO.Config();cfg.setAiSuggestionMin(0);cfg.setAiSuggestionMax(properties.getAiMaxPoints());cfg.setReviewMin(0);cfg.setReviewMax(properties.getManualMaxPoints());cfg.setManualMin(0);cfg.setManualMax(properties.getManualMaxPoints());cfg.setThresholds(properties.getStages());out.setConfig(cfg);out.setAxesConfigured(axesConfigured(userId));out.setAxesVersion(out.isAxesConfigured() ? definitionVersion(axes) : 0);out.setTotalPoints(totals.values().stream().mapToLong(Long::longValue).sum());var stage=new GrowthOverviewVO.Stage();int idx=0;for(int i=0;i<properties.getStages().size();i++)if(out.getTotalPoints()>=properties.getStages().get(i))idx=i;stage.setIndex(idx);stage.setLabel(List.of("萌芽","积累","进阶","稳步","丰盛").get(Math.min(idx,4)));stage.setThreshold(properties.getStages().get(idx));out.setStage(stage);for(var a:axes){var v=new GrowthOverviewVO.Axis();v.setId(a.getDimensionId());v.setName(a.getName());v.setDescription(a.getDescription());v.setDefinitionVersion(a.getDefinitionVersion());v.setTotalPoints(totals.getOrDefault(a.getDimensionId(),0L));int s=0;for(int i=0;i<properties.getStages().size();i++)if(v.getTotalPoints()>=properties.getStages().get(i))s=i;v.setStageIndex(s);out.getAxes().add(v);}for(var e:rows.stream().filter(r->r.getPoints()!=null&&r.getPoints()>0).limit(20).toList())out.getRecentEntries().add(entryVO(userId,e,axes));return out;}
 @Override @Transactional public GrowthOverviewVO adjustManual(UUID userId,GrowthAdjustmentDTO dto){if(dto.getRequestId()==null)throw new BusinessException(400,"requestId 必填以保证重试幂等");requireSetupForWrite(userId);var old=entriesMapper.selectOne(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getUserId,userId).eq(GrowthEntry::getActionId,dto.getRequestId()));if(old!=null)return overview(userId);var targetAxis=axis(userId,dto.getDimensionId());if(dto.getEntryId()!=null){var entry=entriesMapper.selectOne(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getId,dto.getEntryId()).eq(GrowthEntry::getUserId,userId));if(entry==null)throw new BusinessException(404,"成长条目不存在");if(!Objects.equals(entry.getVersion(),dto.getExpectedVersion()))throw new BusinessException(409,"成长条目已变化，请刷新");entryHistoryMapper.insert(entry.getId(),userId,entry.getDimensionId(),entry.getPoints(),entry.getReason(),entry.getDefinitionVersion(),entry.getVersion(),dto.getRequestId());entry.setDimensionId(dto.getDimensionId());entry.setDefinitionVersion(targetAxis.getDefinitionVersion());entry.setPoints(dto.getPoints());entry.setReason(dto.getReason());entry.setVersion(entry.getVersion()+1);entriesMapper.updateById(entry);}else{var e=new GrowthEntry();e.setUserId(userId);e.setDimensionId(dto.getDimensionId());e.setPoints(dto.getPoints());e.setReason(dto.getReason());e.setDefinitionVersion(targetAxis.getDefinitionVersion());e.setSourceType("manual");e.setActionId(dto.getRequestId());e.setVersion(1L);e.setCreatedAt(OffsetDateTime.now());entriesMapper.insert(e);}return overview(userId);}
 @Override @Transactional public void applyConfirmedRecord(UUID userId,Long recordId,UUID actionId,List<GrowthAdjustmentDTO> suggestions,long expectedAxesVersion){if(suggestions==null||suggestions.isEmpty())return;requireSetupForWrite(userId);if(axesVersion(userId)!=expectedAxesVersion)throw new BusinessException(409,"成长维度已变化，请重新审核建议");for(var d:suggestions){if(d.getPoints()==null||d.getPoints()<0||d.getPoints()>properties.getManualMaxPoints())throw new BusinessException(400,"AI 成长建议分数越界");validateAxis(userId,d.getDimensionId());if(d.getPoints()==0)continue;var exists=entriesMapper.selectOne(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getUserId,userId).eq(GrowthEntry::getSourceRecordId,recordId).eq(GrowthEntry::getDimensionId,d.getDimensionId()));if(exists!=null)continue;var e=new GrowthEntry();e.setUserId(userId);e.setDimensionId(d.getDimensionId());e.setPoints(d.getPoints());e.setReason(d.getReason());e.setDefinitionVersion(axis(userId,d.getDimensionId()).getDefinitionVersion());e.setSourceType("record");e.setSourceRecordId(recordId);e.setActionId(actionId);e.setVersion(1L);e.setCreatedAt(OffsetDateTime.now());entriesMapper.insert(e);}}
 @Override public List<?> entries(UUID userId){var axes=axes(userId);return entriesMapper.selectList(new LambdaQueryWrapper<GrowthEntry>().eq(GrowthEntry::getUserId,userId).orderByDesc(GrowthEntry::getCreatedAt)).stream().filter(e->e.getPoints()!=null&&e.getPoints()>0).map(e->entryVO(userId,e,axes)).toList();}
 private GrowthOverviewVO.Entry entryVO(UUID userId,GrowthEntry e,List<GrowthAxis> axes){var v=new GrowthOverviewVO.Entry();v.setId(e.getId());v.setDimensionId(e.getDimensionId());v.setDefinitionVersion(e.getDefinitionVersion());v.setPoints(e.getPoints());v.setReason(e.getReason());v.setSourceType(e.getSourceType());v.setSourceRecordId(e.getSourceRecordId());v.setVersion(e.getVersion());v.setCreatedAt(e.getCreatedAt()==null?null:e.getCreatedAt().toString());GrowthAxis current=axes.stream().filter(a->a.getDimensionId().equals(e.getDimensionId())).findFirst().orElse(null);var hist=axisHistoryMapper.findSnapshot(userId,e.getDimensionId(),e.getDefinitionVersion());if(hist!=null){v.setAxisName(hist.getName());v.setAxisDescription(hist.getDescription());}if(v.getAxisName()==null&&current!=null){v.setAxisName(current.getName());v.setAxisDescription(current.getDescription());}return v;}
    @Override
    @Transactional
    public List<GrowthAxis> updateAxes(UUID userId, long expectedVersion, List<GrowthProperties.Axis> values) {
        Boolean configured = axesMapper.lockSetup(userId);
        if (configured == null) throw new BusinessException(404, "用户不存在");
        if (axesLocked(userId)) throw new BusinessException(409, "已有成长记录，五维定义已锁定");

        var stored = storedAxes(userId);
        var current = stored.isEmpty() ? axes(userId) : stored;
        if ((configured ? definitionVersion(current) : 0) != expectedVersion) {
            throw new BusinessException(409, "成长维度已变化，请刷新");
        }
        var expectedIds = current.stream().map(GrowthAxis::getDimensionId).collect(Collectors.toSet());
        if (values == null || values.size() != expectedIds.size() || values.stream().anyMatch(Objects::isNull)
                || !values.stream().map(GrowthProperties.Axis::getId).collect(Collectors.toSet()).equals(expectedIds)) {
            throw new BusinessException(400, "必须保留恰好五个维度槽位");
        }
        for (var value : values) {
            if (value.getName() == null || value.getName().isBlank() || value.getName().length() > 80
                    || value.getDescription() == null || value.getDescription().isBlank()
                    || value.getDescription().length() > 500) {
                throw new BusinessException(400, "维度名称或说明无效");
            }
        }

        for (var axis : current) {
            if (stored.isEmpty()) {
                axis.setUpdatedAt(OffsetDateTime.now());
                axesMapper.insertDefaultIfAbsent(axis);
            }
            snapshot(userId, axis);
            var value = values.stream().filter(v -> v.getId().equals(axis.getDimensionId())).findFirst().orElseThrow();
            String name = value.getName().trim();
            String description = value.getDescription().trim();
            boolean edited = !Objects.equals(axis.getName(), name) || !Objects.equals(axis.getDescription(), description);
            // Invalidate suggestions originating from automatically materialized, unconfirmed defaults.
            boolean activateLegacyVersion = !configured && !stored.isEmpty() && axis == current.get(0);
            if (edited || activateLegacyVersion) {
                axis.setName(name);
                axis.setDescription(description);
                axis.setDefinitionVersion(axis.getDefinitionVersion() + 1);
                axis.setUpdatedAt(OffsetDateTime.now());
                axesMapper.updateDefinition(axis);
                snapshot(userId, axis);
            }
        }
        if (!configured) axesMapper.confirmSetup(userId);
        return current;
    }

    private void snapshot(UUID userId, GrowthAxis axis) {
        axisHistoryMapper.insertIfAbsent(userId, axis.getDimensionId(), axis.getDefinitionVersion(),
                axis.getName(), axis.getDescription());
    }

 private GrowthAxis axis(UUID userId,String id){return axes(userId).stream().filter(a->a.getDimensionId().equals(id)).findFirst().orElseThrow(()->new BusinessException(400,"未知成长维度"));}
 private void validateAxis(UUID userId,String id){axis(userId,id);}
}
