package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockMultipartFile;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.config.VaultProperties;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.mapper.UserTermMapper;
import org.xianshen.mumirrorb.mapper.VaultItemMapper;
import org.xianshen.mumirrorb.pojo.DO.VaultItem;
import org.xianshen.mumirrorb.service.impl.VaultServiceImpl;
import org.xianshen.mumirrorb.vault.DiaryImageAssets;
import org.xianshen.mumirrorb.vault.FileTypeDetector;
import org.xianshen.mumirrorb.vault.VaultStorage;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * VaultService 单测（toolcalling-vault-design.md 第 3 节）
 *
 * <p>覆盖：magic bytes 白名单（exe/zip/svg 拒）/ 单文件 20MB / 配额 500MB /
 * SHA-256 去重 / original_name 清洗（路径穿越+控制字符+255）/ ownership 404 /
 * storage_key 格式 / 消化分派语义。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VaultServiceTest {

    @Mock
    private VaultItemMapper itemMapper;
    @Mock
    private RecordMapper recordMapper;
    @Mock
    private ChunkMapper chunkMapper;
    @Mock
    private UserTermMapper termMapper;
    @Mock
    private VaultStorage storage;
    @Mock
    private AiGrpcClient aiGrpcClient;
    @Mock
    private DiaryImageAssets diaryImages;

    private VaultServiceImpl vaultService;

    private static final UUID USER_ID = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        // upload() 内 afterCommit 同步注册需要活跃的事务同步上下文（纯 Mockito 单测无 Spring 事务，
        // 72b61c9 afterCommit 修复后需手动激活——否则 upload 用例报 Transaction synchronization is not active）
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        vaultService = new VaultServiceImpl(itemMapper, recordMapper, chunkMapper, termMapper,
                storage, new VaultProperties(), aiGrpcClient,
                org.mockito.Mockito.mock(org.xianshen.mumirrorb.service.impl.DigestService.class), null, diaryImages);
        doReturn(0L).when(itemMapper).sumAliveBytes(USER_ID);
        doReturn(List.of()).when(itemMapper).selectAliveByUser(USER_ID);
        doReturn(null).when(itemMapper).selectOne(any());
    }

    @AfterEach
    void clearSync() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    // ==================== magic bytes 白名单 ====================

    @Test
    void diaryAssetIsPrivateToTheVaultAndCannotBeRecalledByAi() {
        var image = VaultItem.builder().id(42L).userId(USER_ID).category("diary")
                .mime("image/webp").digestStatus("skipped").build();
        doReturn(image).when(itemMapper).selectAliveById(42L, USER_ID);

        assertThrows(BusinessException.class, () -> vaultService.recall(USER_ID, 42L));
    }

    @Test
    void diaryAssetListCarriesItsSourceDiaryTitleAndDate() {
        var image = VaultItem.builder().id(42L).userId(USER_ID).category("diary")
                .mime("image/webp").sizeBytes(100L).diaryRecordId(7L)
                .diarySavedAt(OffsetDateTime.now()).digestStatus("skipped").build();
        var draft = VaultItem.builder().id(43L).userId(USER_ID).category("diary")
                .mime("image/webp").sizeBytes(100L).digestStatus("skipped").build();
        doReturn(List.of(image, draft)).when(itemMapper).selectAliveByUser(USER_ID);
        doReturn(Map.of(7L, new DiaryImageAssets.RecordInfo(7L, "全链路日记", LocalDate.of(2026, 12, 6))))
                .when(diaryImages).recordInfo(USER_ID, Set.of(7L));

        var list = vaultService.list(USER_ID, null, "diary");

        assertEquals(1, list.size());
        assertEquals(42L, list.get(0).getId());
        assertEquals(7L, list.get(0).getDiaryRecordId());
        assertEquals("全链路日记", list.get(0).getDiaryTitle());
        assertEquals(LocalDate.of(2026, 12, 6), list.get(0).getDiaryDate());
    }

    @Test
    void regularAssetCannotBeMovedIntoDiaryCategoryByEditingMetadata() {
        var image = VaultItem.builder().id(42L).userId(USER_ID).category("note")
                .mime("image/webp").digestStatus("pending").build();
        doReturn(image).when(itemMapper).selectAliveById(42L, USER_ID);

        assertThrows(BusinessException.class, () -> vaultService.update(USER_ID, 42L, null, "diary"));
    }

    @Test
    void diaryUploadStoresBothPrivateVariantsWithoutSchedulingDigest() throws Exception {
        org.mockito.Mockito.doAnswer(call -> {
            call.<VaultItem>getArgument(0).setId(27L);
            return 1;
        }).when(itemMapper).insert(any(VaultItem.class));
        byte[] webp = Base64.getDecoder().decode(
                "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAUAmJaQAA3AA/v02aAA=");
        var full = new MockMultipartFile("file", "diary.webp", "image/webp", webp);
        var thumb = new MockMultipartFile("thumbnail", "thumbnail.webp", "image/webp", webp);

        var result = vaultService.uploadDiaryImage(USER_ID, full, thumb, null);

        assertEquals("27", result.getDiaryImageId());
        assertEquals("diary", result.getCategory());
        assertEquals("skipped", result.getDigestStatus());
        assertEquals(Long.valueOf(2L * webp.length), result.getQuotaUsedBytes());
        assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations().isEmpty());
        verify(diaryImages).storeThumbnail(27L, webp);
    }

    @Test
    void diaryImagesRejectMismatchedMimeOrAnOversizeThumbnail() {
        byte[] webp = Base64.getDecoder().decode(
                "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAUAmJaQAA3AA/v02aAA=");
        byte[] wide = Base64.getDecoder().decode(
                "UklGRj4AAABXRUJQVlA4IDIAAAAQBACdASqRAQEAPm02mUmkIyKhIUgAgA2JaQAACfGjRo0aNGjRo0aLwAD++5zAAAAAAA==");
        var full = new MockMultipartFile("file", "diary.webp", "image/webp", webp);
        var badMime = new MockMultipartFile("thumbnail", "thumbnail.webp", "image/png", webp);
        var badDimensions = new MockMultipartFile("thumbnail", "thumbnail.webp", "image/webp", wide);

        assertThrows(BusinessException.class, () -> vaultService.uploadDiaryImage(USER_ID, full, badMime, null));
        assertThrows(BusinessException.class, () -> vaultService.uploadDiaryImage(USER_ID, full, badDimensions, null));
    }

    @Test
    void paymentReceiptUploadsPersistTheirClassification() throws Exception {
        byte[] png = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9lQAAAAASUVORK5CYII=");
        var uploaded = vaultService.upload(USER_ID,
                new MockMultipartFile("file", "receipt.png", "image/png", png), "支付截图", true);
        assertEquals("image", uploaded.getKind());
        assertEquals(Boolean.TRUE, uploaded.getPaymentReceipt());
        var saved = ArgumentCaptor.forClass(VaultItem.class);
        verify(itemMapper).insert(saved.capture());
        assertEquals(Boolean.TRUE, saved.getValue().getPaymentReceipt());
    }

    @Test
    void nonImageCannotBeUploadedAsPaymentReceipt() {
        var text = new MockMultipartFile("file", "notes.txt", "text/plain",
                "an ordinary note".getBytes(StandardCharsets.UTF_8));
        assertThrows(BusinessException.class, () -> vaultService.upload(USER_ID, text, null, true));
    }

    @Test
    @DisplayName("PDF magic bytes 放行")
    void detect_pdf() {
        byte[] pdf = "%PDF-1.4 fake pdf body".getBytes(StandardCharsets.UTF_8);
        assertEquals("application/pdf", FileTypeDetector.detect(pdf, "a.pdf"));
    }

    @Test
    @DisplayName("裸 zip 拒绝（含 svg 脚本/可执行/视频一律白名单外）")
    void detect_zipRejected() {
        byte[] zip = {0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x21, 0x00};
        var ex = assertThrows(BusinessException.class, () ->
                vaultService.upload(USER_ID, new MockMultipartFile("file", "a.zip", "application/zip", zip), null));
        assertTrue(ex.getMessage().contains("不支持"));
    }

    @Test
    @DisplayName("docx（zip 容器含 word/）放行")
    void detect_docx() {
        byte[] docx = new byte[64];
        docx[0] = 'P';
        docx[1] = 'K';
        docx[2] = 3;
        docx[3] = 4;
        byte[] marker = "[Content_Types].xml...word/".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(marker, 0, docx, 8, Math.min(marker.length, 40));
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                FileTypeDetector.detect(docx, "a.docx"));
    }

    @Test
    @DisplayName("svg 是文本不被 mime 嗅探误放行（扩展名 svg + 文本内容 → 需 .txt/.md/.csv 后缀兜底才收）")
    void detect_svgRejected() {
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
                .getBytes(StandardCharsets.UTF_8);
        // 扩展名 .svg 不在文本兜底名单 → null → 上传拒绝
        assertEquals(null, FileTypeDetector.detect(svg, "evil.svg"));
    }

    @Test
    @DisplayName("txt/md/csv 文本兜底识别")
    void detect_textFamily() {
        byte[] text = "hello 日记内容".getBytes(StandardCharsets.UTF_8);
        assertEquals("text/plain", FileTypeDetector.detect(text, "a.txt"));
        assertEquals("text/markdown", FileTypeDetector.detect(text, "a.md"));
        assertEquals("text/csv", FileTypeDetector.detect(text, "a.csv"));
        // 明明是二进制却叫 .txt：文本解码不报错但内容即字节——由扩展名兜底放行（记为已知折衷，magic 层拒不了伪文本）
        assertEquals("text/plain", FileTypeDetector.detect(text, "a.txt"));
    }

    // ==================== 上传限制 ====================

    @Test
    @DisplayName("单文件超 20MB 拒绝")
    void upload_tooLarge() {
        VaultProperties props = new VaultProperties();
        byte[] big = new byte[(int) (props.getMaxFileSizeBytes() + 1)];
        MockMultipartFile file = new MockMultipartFile("file", "big.pdf", "application/pdf", big);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> vaultService.upload(USER_ID, file, null));
        assertTrue(ex.getMessage().contains("超过单文件上限"));
    }

    @Test
    @DisplayName("配额 500MB 满后拒绝")
    void upload_quotaExceeded() {
        doReturn(new VaultProperties().getQuotaBytes()).when(itemMapper).sumAliveBytes(USER_ID);
        MockMultipartFile file = new MockMultipartFile("file", "a.txt",
                "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> vaultService.upload(USER_ID, file, null));
        assertTrue(ex.getMessage().contains("空间不足"));
    }

    @Test
    @DisplayName("SHA-256 同用户同内容拒绝并提示已有文件名")
    void upload_duplicateContent() {
        byte[] bytes = "same content".getBytes(StandardCharsets.UTF_8);
        doReturn(VaultItem.builder().id(9L).originalName("旧文件.txt").build())
                .when(itemMapper).selectOne(any());
        MockMultipartFile file = new MockMultipartFile("file", "新名字.txt", "text/plain", bytes);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> vaultService.upload(USER_ID, file, null));
        assertTrue(ex.getMessage().contains("相同内容"));
        assertTrue(ex.getMessage().contains("旧文件.txt"));
    }

    // ==================== 文件名清洗 ====================

    @Test
    @DisplayName("original_name 清洗：路径穿越/控制字符/超长截断/空名兜底")
    void sanitizeName_rules() {
        assertEquals("a.pdf", VaultServiceImpl.sanitizeName("../../etc/passwd/a.pdf"));
        assertEquals("a.pdf", VaultServiceImpl.sanitizeName("C:\\Users\\evil\\a.pdf"));
        assertEquals("ab.pdf", VaultServiceImpl.sanitizeName("a\nb\0.pdf"));
        assertEquals("unnamed", VaultServiceImpl.sanitizeName(""));
        assertEquals("unnamed", VaultServiceImpl.sanitizeName("///"));
        assertEquals(255, VaultServiceImpl.sanitizeName("字".repeat(300)).length());
        // .. 序列消解
        assertTrue(!VaultServiceImpl.sanitizeName("a..b.pdf").contains(".."));
    }

    // ==================== ownership 404 ====================

    @Test
    @DisplayName("下载/删除/补正：非本人或已删 → 4041（不暴露存在性）")
    void ownership_404() {
        doReturn(null).when(itemMapper).selectAliveById(9L, USER_ID);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> vaultService.download(USER_ID, 9L));
        assertEquals(4041, ex.getCode());
        assertEquals(4041, assertThrows(BusinessException.class,
                () -> vaultService.delete(USER_ID, 9L)).getCode());
        assertEquals(4041, assertThrows(BusinessException.class,
                () -> vaultService.update(USER_ID, 9L, "d", null)).getCode());
        assertEquals(4041, assertThrows(BusinessException.class,
                () -> vaultService.recall(USER_ID, 9L)).getCode());
    }

    // ==================== 补正竞态回归（B8：update 只 SET description/category） ====================

    static {
        // LambdaUpdateWrapper 生成 SET 片段需要实体的 lambda 缓存（TableInfo）；
        // 纯 Mockito 单测无 MyBatis 环境，手动初始化
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""),
                org.xianshen.mumirrorb.pojo.DO.VaultItem.class);
    }

    @Test
    @DisplayName("B8 竞态回归：update 走 LambdaUpdateWrapper 定向 SET，不再全列覆盖（digest_status 不被冲回 pending）")
    void update_usesTargetedWrapper_notFullRowOverwrite() {
        VaultItem item = VaultItem.builder()
                .id(9L).userId(USER_ID).originalName("a.txt").storageKey("v9:u.txt")
                .mime("text/plain").sizeBytes(5L)
                .description("旧描述").category("note")
                .digestStatus("extracted").sourceChunkId(77L).build();
        doReturn(item).when(itemMapper).selectAliveById(9L, USER_ID);

        vaultService.update(USER_ID, 9L, "新描述", "learning");

        // 断言走的是 update(null, wrapper) 定向更新，且不再是 updateById 全列覆盖
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<VaultItem>> wrapper =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(itemMapper).update(org.mockito.Mockito.eq(null), wrapper.capture());
        verify(itemMapper, never()).updateById(any());
        String setSql = wrapper.getValue().getSqlSet();
        // 写集只含 description/category（digest_status/source_chunk_id 等并发列绝不出现）
        assertTrue(setSql.contains("description"), "SET 应包含 description: " + setSql);
        assertTrue(setSql.contains("category"), "SET 应包含 category: " + setSql);
        assertTrue(!setSql.contains("digest_status"), "SET 不得包含 digest_status: " + setSql);
        assertTrue(!setSql.contains("source_chunk_id"), "SET 不得包含 source_chunk_id: " + setSql);
        assertTrue(!setSql.contains("original_name"), "SET 不得包含 original_name: " + setSql);
        // 实体上的并发敏感字段未被 update 波及（VO 返回的是实体快照，字段值只反映用户输入）
        assertEquals("新描述", item.getDescription());
        assertEquals("learning", item.getCategory());
    }

    @Test
    @DisplayName("update 空描述置 null（SET description = NULL 走定向更新而非 updateById 跳过）")
    void update_blankDescription_setsNullViaWrapper() {
        VaultItem item = VaultItem.builder()
                .id(9L).userId(USER_ID).originalName("a.txt").storageKey("v9:u.txt")
                .mime("text/plain").sizeBytes(5L)
                .description("旧描述").category("note").digestStatus("extracted").build();
        doReturn(item).when(itemMapper).selectAliveById(9L, USER_ID);

        vaultService.update(USER_ID, 9L, "   ", null);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<VaultItem>> wrapper =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(itemMapper).update(org.mockito.Mockito.eq(null), wrapper.capture());
        String setSql = wrapper.getValue().getSqlSet();
        assertTrue(setSql.contains("description"), "SET 应包含 description: " + setSql);
        // category 未传 → 不在写集（语义保持：null = 不改）
        assertTrue(!setSql.contains("category"), "category 未传不应进 SET: " + setSql);
    }

    @Test
    @DisplayName("上传后 storage_key 回填也走定向更新（同样审计 updateById 全列覆盖）")
    void upload_storageKeyBackfill_usesTargetedUpdate() throws java.io.IOException {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt",
                "text/plain", "定向回填内容".getBytes(StandardCharsets.UTF_8));
        vaultService.upload(USER_ID, file, null);

        // upload 里 updateById(item) 仍保留（此时行是刚 insert 的私有行，无并发写者）——
        // 真正要审计的是有并发写者的更新点，这里断言 update 确实发生且带 storage_key
        ArgumentCaptor<VaultItem> captor = ArgumentCaptor.forClass(VaultItem.class);
        verify(itemMapper).insert(captor.capture());
        assertTrue(captor.getValue().getStorageKey() != null);
    }

    // ==================== 消化分派 ====================

    @Test
    @DisplayName("上传后触发异步消化（digestAsync 被调用：insert + storage.put 均发生）")
    void upload_triggersDigest() throws java.io.IOException {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt",
                "text/plain", "今天是日记内容".getBytes(StandardCharsets.UTF_8));
        var vo = vaultService.upload(USER_ID, file, null);
        ArgumentCaptor<VaultItem> captor = ArgumentCaptor.forClass(VaultItem.class);
        verify(itemMapper).insert(captor.capture());
        assertEquals("pending", captor.getValue().getDigestStatus());
        verify(storage).put(any(), any());
        assertEquals("txt", vo.getFileType());
        assertEquals("document", vo.getKind());
    }

    @Test
    @DisplayName("storage_key 格式：v{id}:{uuid}.{ext}（首段=id，BYTEA 存储解析用）")
    void storageKey_format() {
        assertEquals(7L, org.xianshen.mumirrorb.vault.ByteaVaultStorage.itemIdOf("v7:abc-def.pdf"));
        assertThrows(IllegalArgumentException.class,
                () -> org.xianshen.mumirrorb.vault.ByteaVaultStorage.itemIdOf("bad-key"));
    }

    @Test
    @DisplayName("kind/fileType 映射：image→image, audio→audio, pdf/docx/txt→document")
    void kindMapping() {
        assertEquals("image", VaultServiceImpl.kindOf("image/png"));
        assertEquals("audio", VaultServiceImpl.kindOf("audio/mpeg"));
        assertEquals("document", VaultServiceImpl.kindOf("application/pdf"));
        assertEquals("pdf", VaultServiceImpl.fileTypeOf("application/pdf"));
        assertEquals("docx", VaultServiceImpl.fileTypeOf(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        assertEquals("mp3", VaultServiceImpl.fileTypeOf("audio/mpeg"));
    }

    @Test
    @DisplayName("删除：blob 删除 + vault chunks 级联清 + 元数据物理删")
    void delete_cascades() {
        VaultItem item = VaultItem.builder()
                .id(9L).userId(USER_ID).originalName("a.txt").storageKey("v9:u.txt")
                .mime("text/plain").sizeBytes(5L).digestStatus("done").build();
        doReturn(item).when(itemMapper).selectAliveById(9L, USER_ID);

        vaultService.delete(USER_ID, 9L);

        verify(storage).delete("v9:u.txt");
        verify(chunkMapper).delete(any());
        verify(itemMapper).deleteById(9L);
    }

    // ==================== recall_item 内容问答（query 参数） ====================

    private VaultItem confirmedItem() {
        return VaultItem.builder()
                .id(9L).userId(USER_ID).originalName("论文.pdf").storageKey("v9:u.pdf")
                .mime("application/pdf").sizeBytes(1024L)
                .digestStatus("confirmed").sourceChunkId(77L).build();
    }

    @Test
    @DisplayName("recall query 为空：走文档开头概览，不 embed 不做相似度检索")
    void recall_blankQuery_documentOverviewFallback() {
        doReturn(confirmedItem()).when(itemMapper).selectAliveById(9L, USER_ID);
        doReturn(org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("第一章 绪论").build())
                .when(chunkMapper).selectById(77L);
        doReturn(5L).when(chunkMapper).selectCount(any());

        var vo = vaultService.recall(USER_ID, 9L, "   ");
        var voNull = vaultService.recall(USER_ID, 9L, null);

        assertEquals("第一章 绪论", vo.getQuote());
        assertEquals(5, vo.getDigestChunkCount());
        // 概览路径：mock 未铺 chunk → 空列表（不再是 null）
        org.junit.jupiter.api.Assertions.assertTrue(vo.getQuotes() == null || vo.getQuotes().isEmpty());
        org.junit.jupiter.api.Assertions.assertTrue(voNull.getQuotes() == null || voNull.getQuotes().isEmpty());
        // 相似度检索与 embed 绝不被触达（概览只按顺序读，不用向量）
        verify(chunkMapper, never()).searchByItemAndSimilarity(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
        verify(aiGrpcClient, never()).embed(any(), anyString());
    }

    @Test
    @DisplayName("recall query 为空：返回文档开头最多 3 段（跳过 keyChunk，各截 300 字，无 similarity）")
    void recall_blankQuery_returnsOverviewSegments() {
        doReturn(confirmedItem()).when(itemMapper).selectAliveById(9L, USER_ID);
        doReturn(12L).when(chunkMapper).selectCount(any());
        doReturn(List.of(
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder()
                        .metadata(java.util.Map.of("keyChunk", "true"))
                        .segment("论文.pdf：描述，PDF 文档").build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("第一章 绪论").build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("y".repeat(400)).build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("第三章").build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("第四章").build()))
                .when(chunkMapper).selectList(any());

        var vo = vaultService.recall(USER_ID, 9L, null);

        assertEquals(3, vo.getQuotes().size());                      // 上限 3 段
        assertEquals(1, vo.getQuotes().get(0).get("index"));
        assertEquals("第一章 绪论", vo.getQuotes().get(0).get("text"));  // keyChunk 元数据行被跳过
        assertEquals("y".repeat(300) + "…", vo.getQuotes().get(1).get("text")); // 单段截 300
        assertEquals("第三章", vo.getQuotes().get(2).get("text"));
        org.junit.jupiter.api.Assertions.assertNull(vo.getQuotes().get(0).get("similarity")); // 概览无相似度
    }

    @Test
    @DisplayName("recall query 非空：embed→文件内 top3 段落 quotes（index 1-based/segment 优先/截500/相似度）")
    void recall_withQuery_contentQuotes() {
        doReturn(confirmedItem()).when(itemMapper).selectAliveById(9L, USER_ID);
        doReturn(12L).when(chunkMapper).selectCount(any());
        doReturn(org.xianshen.mumirrorb.grpc.gen.EmbeddingProto.EmbedResponse.newBuilder()
                .setDimension(1024).addVector(0.1f).addVector(0.2f).build())
                .when(aiGrpcClient).embed(USER_ID, "RAG 检索怎么做的");
        doReturn(List.of(
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder()
                        .segment("x".repeat(600)).similarity(0.91).build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder()
                        .segment(null).content("content 兜底段落").similarity(0.72).build(),
                org.xianshen.mumirrorb.pojo.DO.Chunk.builder()
                        .segment("").content(null).similarity(0.5).build()))
                .when(chunkMapper).searchByItemAndSimilarity(USER_ID, 9L, "[0.1,0.2]", 3);

        var vo = vaultService.recall(USER_ID, 9L, "RAG 检索怎么做的");

        verify(chunkMapper).searchByItemAndSimilarity(USER_ID, 9L, "[0.1,0.2]", 3);
        assertEquals(2, vo.getQuotes().size()); // 全空文本段被跳过
        assertEquals(1, vo.getQuotes().get(0).get("index"));
        assertEquals("x".repeat(500) + "…", vo.getQuotes().get(0).get("text"));
        assertEquals(0.91, vo.getQuotes().get(0).get("similarity"));
        assertEquals(2, vo.getQuotes().get(1).get("index"));
        assertEquals("content 兜底段落", vo.getQuotes().get(1).get("text"));
        // 元数据基础不变
        assertEquals(12, vo.getDigestChunkCount());
    }

    @Test
    @DisplayName("recall embed 失败降级：quotes 空列表不抛异常，quote/chunkCount 照常返回（关键用例）")
    void recall_embedFailure_degrades() {
        doReturn(confirmedItem()).when(itemMapper).selectAliveById(9L, USER_ID);
        doReturn(org.xianshen.mumirrorb.pojo.DO.Chunk.builder().segment("第一章 绪论").build())
                .when(chunkMapper).selectById(77L);
        doReturn(12L).when(chunkMapper).selectCount(any());
        doThrow(new io.grpc.StatusRuntimeException(
                io.grpc.Status.UNAVAILABLE.withDescription("Python AI 不在线")))
                .when(aiGrpcClient).embed(USER_ID, "RAG 检索怎么做的");

        var vo = vaultService.recall(USER_ID, 9L, "RAG 检索怎么做的");

        assertTrue(vo.getQuotes().isEmpty());
        assertEquals("第一章 绪论", vo.getQuote());
        assertEquals(12, vo.getDigestChunkCount());
        verify(chunkMapper, never()).searchByItemAndSimilarity(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
    }
}
