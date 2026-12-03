package org.xianshen.mumirrorb.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.xianshen.mumirrorb.action.GlossaryRevisionHandler;
import org.xianshen.mumirrorb.grpc.gen.RecordProcessorProto;
import org.xianshen.mumirrorb.mapper.ActionProposalMapper;
import org.xianshen.mumirrorb.mapper.UserTermMapper;
import org.xianshen.mumirrorb.pojo.DO.Chunk;
import org.xianshen.mumirrorb.pojo.DO.UserTerm;
import org.xianshen.mumirrorb.pojo.DTO.ActionPrepareDTO;
import org.xianshen.mumirrorb.pojo.VO.ActionProposalVO;
import org.xianshen.mumirrorb.service.ActionProposalService;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class GlossaryRevisions {
    private final UserTermMapper terms;
    private final ActionProposalMapper proposals;
    private final ActionProposalService actions;
    private final ObjectMapper json;

    void propose(UUID user, UserTerm current, Chunk source, RecordProcessorProto.ExtractTermsReply.TermCandidate candidate) {
        if (current == null || current.getVersion() == null || source == null || source.getRecordId() == null
                || source.getContentVersion() == null || !"confirmed".equals(current.getStatus())
                || !terms.isReadableSource(user, source.getRecordId(), source.getId(), source.getContentVersion())) return;
        String definition = candidate.getDescription().strip();
        if (definition.isEmpty() || definition.length() > 500) return;
        var aliases = GlossaryServiceImpl.normalizeAliases(candidate.getAliasesList()).stream()
                .filter(alias -> alias.length() <= 100).limit(20).toList();
        if (definition.equals(current.getDescription()) && aliases.equals(GlossaryServiceImpl.norm(current.getAliases()))) return;
        // A repeated extraction of the same suggestion for the same active revision produces the same card.
        var spec = json.createObjectNode().put("termId", current.getId()).put("baseVersion", current.getVersion())
                .put("description", definition);
        spec.set("aliases", json.valueToTree(aliases));
        spec.put("sourceRecordId", source.getRecordId()).put("sourceChunkId", source.getId())
                .put("sourceContentVersion", source.getContentVersion());
        String key = "glossary.revise." + UUID.nameUUIDFromBytes(spec.toString().getBytes(StandardCharsets.UTF_8));
        spec.put("expiresAt", OffsetDateTime.now().plusDays(7).toString());
        actions.prepare(user, new ActionPrepareDTO(GlossaryRevisionHandler.KIND, spec, key, null, null));
    }

    public List<ActionProposalVO> list(UUID user) {
        return proposals.listGlossaryRevisions(user).stream().map(ActionProposalVO::from).toList();
    }
}
