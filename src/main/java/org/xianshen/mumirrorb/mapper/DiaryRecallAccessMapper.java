
package org.xianshen.mumirrorb.mapper;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Checks current diary visibility through the same view the Graph reads. */
@Mapper
public interface DiaryRecallAccessMapper {
    record ReadableRef(long recordId, Long chunkId) { }
    record ReadableQuote(long recordId, long chunkId, String segment) { }

    @Select("""
            <script>
            SELECT record_id, chunk_id, segment FROM mirror_ai.record_chunks
            WHERE user_id = #{userId} AND record_id IN
            <foreach collection="recordIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    @ConstructorArgs({@Arg(column = "record_id", javaType = long.class),
            @Arg(column = "chunk_id", javaType = long.class), @Arg(column = "segment", javaType = String.class)})
    List<ReadableQuote> selectReadableQuotes(@Param("userId") UUID userId, @Param("recordIds") Set<Long> recordIds);

    @Select("""
            <script>
            SELECT DISTINCT record_id,
              <choose>
                <when test="!chunkIds.isEmpty()">
                  CASE WHEN chunk_id IN
                  <foreach collection="chunkIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                  THEN chunk_id END
                </when>
                <otherwise>NULL::bigint</otherwise>
              </choose> AS chunk_id
            FROM mirror_ai.record_chunks
            WHERE user_id = #{userId} AND record_id IN
            <foreach collection="recordIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    @ConstructorArgs({@Arg(column = "record_id", javaType = long.class), @Arg(column = "chunk_id", javaType = Long.class)})
    List<ReadableRef> selectReadableRefs(@Param("userId") UUID userId,
                                         @Param("recordIds") Set<Long> recordIds,
                                         @Param("chunkIds") Set<Long> chunkIds);
}
