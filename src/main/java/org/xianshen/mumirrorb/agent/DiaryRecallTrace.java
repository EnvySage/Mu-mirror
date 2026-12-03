
package org.xianshen.mumirrorb.agent;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.xianshen.mumirrorb.grpc.gen.AgentProto;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
record DiaryRecallTrace(
        String problemType, String dateFrom, String dateTo, List<Long> candidateRecordIds,
        List<Read> reads, String coverage, List<Long> citedRecordIds, String stopReason) {

    private static final Set<String> PROBLEM_TYPES =
            Set.of("detail", "overview", "personal", "business", "diary", "unknown");
    private static final Set<String> COVERAGE =
            Set.of("unknown", "partial", "full", "empty", "failed", "ambiguous");
    private static final Set<String> READ_STATUS = Set.of("unknown", "full", "partial", "empty", "failed");
    private static final Set<String> STOP_REASONS = Set.of(
            "done", "cancelled", "total_deadline", "loop_budget", "duplicate_call", "planner_error",
            "max_rounds", "read_error", "no_material", "empty_result", "clarify", "output_error",
            "write_failed", "write_completed", "write_disabled", "action_prepared", "unknown");

    DiaryRecallTrace {
        problemType = allowed(problemType, PROBLEM_TYPES);
        dateFrom = calendarDate(dateFrom);
        dateTo = calendarDate(dateTo);
        candidateRecordIds = ids(candidateRecordIds);
        reads = (reads == null ? List.<Read>of() : reads).stream()
                .filter(read -> read != null && read.recordId() > 0).limit(12).toList();
        coverage = allowed(coverage, COVERAGE);
        citedRecordIds = ids(citedRecordIds);
        stopReason = allowed(stopReason, STOP_REASONS);
    }

    static DiaryRecallTrace fromProto(AgentProto.DiaryRecallTrace source) {
        List<Read> pages = source.getReadsList().stream().limit(12)
                .map(read -> new Read(read.getRecordId(), read.getChunkIdsList(), read.getOffset(), read.getStatus()))
                .toList();
        return new DiaryRecallTrace(source.getProblemType(), source.getDateFrom(), source.getDateTo(),
                source.getCandidateRecordIdsList(), pages, source.getCoverage(),
                source.getCitedRecordIdsList(), source.getStopReason());
    }

    Set<Long> recordIds() {
        Set<Long> result = new LinkedHashSet<>(candidateRecordIds);
        reads.forEach(read -> result.add(read.recordId()));
        result.addAll(citedRecordIds);
        return result;
    }

    Set<Long> chunkIds() {
        Set<Long> result = new LinkedHashSet<>();
        reads.forEach(read -> result.addAll(read.chunkIds()));
        return result;
    }

    DiaryRecallTrace authorized(List<org.xianshen.mumirrorb.mapper.DiaryRecallAccessMapper.ReadableRef> refs) {
        Set<Long> visibleRecords = new HashSet<>();
        Map<Long, Set<Long>> visibleChunks = new HashMap<>();
        for (var ref : refs) {
            visibleRecords.add(ref.recordId());
            if (ref.chunkId() != null) {
                visibleChunks.computeIfAbsent(ref.recordId(), ignored -> new HashSet<>()).add(ref.chunkId());
            }
        }
        List<Long> candidates = candidateRecordIds.stream().filter(visibleRecords::contains).toList();
        List<Long> cited = citedRecordIds.stream().filter(visibleRecords::contains).toList();
        // Keep an empty recorded page only while the associated entry is readable.
        // Omit a partially revoked page because its original offset could describe hidden chunks.
        List<Read> pages = reads.stream().filter(read -> visibleRecords.contains(read.recordId())
                && visibleChunks.getOrDefault(read.recordId(), Set.of()).containsAll(read.chunkIds())).toList();
        String currentCoverage = candidates.size() != candidateRecordIds.size() || cited.size() != citedRecordIds.size()
                || pages.size() != reads.size() ? "unknown" : coverage;
        return new DiaryRecallTrace(problemType, dateFrom, dateTo, candidates, pages, currentCoverage, cited, stopReason);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Read(long recordId, List<Long> chunkIds, Integer offset, String status) {
        Read {
            chunkIds = ids(chunkIds);
            if (offset != null && (offset < 0 || offset > 10_000)) offset = null;
            status = allowed(status, READ_STATUS);
        }
    }

    private static List<Long> ids(List<Long> values) {
        return values == null ? List.of() : values.stream()
                .filter(id -> id != null && id > 0).distinct().limit(20).toList();
    }

    private static String allowed(String value, Set<String> values) {
        return value != null && values.contains(value) ? value : "unknown";
    }

    private static String calendarDate(String value) {
        if (value == null || value.length() != 10) return null;
        try {
            return LocalDate.parse(value).toString();
        } catch (DateTimeParseException badDate) {
            return null;
        }
    }
}
