package org.xianshen.mumirrorb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.xianshen.mumirrorb.common.enums.ResultCode;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.config.VaultProperties;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.grpc.gen.EmbeddingProto;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.mapper.UserTermMapper;
import org.xianshen.mumirrorb.mapper.VaultItemMapper;
import org.xianshen.mumirrorb.pojo.DO.Chunk;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.pojo.DO.UserTerm;
import org.xianshen.mumirrorb.pojo.DO.VaultBlob;
import org.xianshen.mumirrorb.pojo.DO.VaultItem;
import org.xianshen.mumirrorb.pojo.VO.VaultItemVO;
import org.xianshen.mumirrorb.service.VaultService;
import org.xianshen.mumirrorb.vault.ByteaVaultStorage;
import org.xianshen.mumirrorb.vault.ContentExtractor;
import org.xianshen.mumirrorb.vault.DiaryImageAssets;
import org.xianshen.mumirrorb.vault.DiaryImageFile;
import org.xianshen.mumirrorb.vault.FileTypeDetector;
import org.xianshen.mumirrorb.vault.VaultStorage;

import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 用户资产保管服务实现（vault；toolcalling-vault-design.md 第 3 节）
 *
 * <p>安全面：magic bytes（不信扩展名）/ original_name 清洗（路径符号+控制字符+255 截断）/
 * SHA-256 同用户去重 / 单文件 20MB + 配额 500MB（VaultProperties 配置化）/
 * 全接口 ownership（非本人或已删一律 4041 不暴露存在性）/ 非图片下载 attachment / 硬删除级联清 chunks。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VaultServiceImpl implements VaultService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM", Locale.ROOT);

    private final VaultItemMapper itemMapper;
    private final RecordMapper recordMapper;
    private final ChunkMapper chunkMapper;
    private final UserTermMapper termMapper;
    private final VaultStorage storage;
    private final VaultProperties props;
    private final AiGrpcClient aiGrpcClient;
    private final DigestService digestService;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final DiaryImageAssets diaryImages;

    // ==================== 上传 ====================

    @Override
    @Transactional
    public VaultItemVO upload(UUID userId, MultipartFile file, String description, boolean paymentReceipt) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "文件为空");
        }
        byte[] bytes = file.getBytes();

        // 1. 单文件上限（配置化）
        if (bytes.length > props.getMaxFileSizeBytes()) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    humanSize(bytes.length) + " 超过单文件上限 " + humanSize(props.getMaxFileSizeBytes()));
        }
        // 2. 配额校验
        long used = checkQuota(userId, bytes.length);
        // 3. magic bytes 白名单（不信扩展名；svg/zip/exe/视频天然拒）
        String mime = FileTypeDetector.detect(bytes, file.getOriginalFilename());
        if (mime == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的文件类型（白名单外或类型不明）");
        }
        validatePaymentReceipt(mime, paymentReceipt);
        // 4. original_name 清洗（路径符号/控制字符/255 截断）
        String originalName = sanitizeName(file.getOriginalFilename());
        // 5. SHA-256 去重（同用户同内容拒绝；uq_vault_sha 唯一索引兜底）
        String sha256 = sha256Hex(bytes);
        VaultItem dup = itemMapper.selectOne(new LambdaQueryWrapper<VaultItem>()
                .eq(VaultItem::getUserId, userId)
                .eq(VaultItem::getSha256, sha256)
                .isNull(VaultItem::getDeletedAt));
        if (dup != null) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "已保存过相同内容的文件：" + dup.getOriginalName() + "（可改个描述重新上传，或直接用它）");
        }
        // 6. 元数据榨取（三层 key 第 1 层，零 LLM）
        String metaHint = ContentExtractor.extractMetadataHint(bytes, mime, originalName);

        // 7. 落元数据（storage_key 先占位 id=0，insert 回填后拼真实 key）
        VaultItem item = VaultItem.builder()
                .userId(userId)
                .originalName(originalName)
                .storageKey("pending")
                .sizeBytes((long) bytes.length)
                .mime(mime)
                .sha256(sha256)
                .category(guessCategory(mime))
                .paymentReceipt(paymentReceipt)
                .description(firstNonBlank(description, metaHint))
                .digestStatus("pending")
                .createdAt(OffsetDateTime.now(ZONE))
                .build();
        storeFile(item, bytes);

        // 9. 消化异步——等事务提交后再触发，避免 digest 线程读不到未提交行（READ_COMMITTED 可见性竞态）
        Long itemId = item.getId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                digestService.digestAsync(userId, itemId);
            }
        });

        log.info("vault 上传成功，用户: {}, id: {}, mime: {}, size: {}",
                userId, item.getId(), mime, humanSize(bytes.length));
        return toVO(item, used + bytes.length, null);
    }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public VaultItemVO uploadDiaryImage(UUID userId, MultipartFile file, MultipartFile thumbnail,
                                        String description) throws IOException {
        var image = DiaryImageFile.read(file, false);
        var thumb = DiaryImageFile.read(thumbnail, true);
        if (description != null && description.length() > 500) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "描述最长 500 字");
        }
        int bytes = image.data().length + thumb.data().length;
        long used = checkQuota(userId, bytes);
        VaultItem item = VaultItem.builder()
                .userId(userId)
                .originalName(sanitizeName(file.getOriginalFilename()))
                .storageKey("pending")
                .sizeBytes((long) image.data().length)
                .mime(image.mime())
                .category(DiaryImageAssets.CATEGORY)
                .paymentReceipt(false)
                .description(firstNonBlank(description, null))
                .digestStatus("skipped")
                .createdAt(OffsetDateTime.now(ZONE))
                .build();
        storeFile(item, image.data());
        diaryImages.storeThumbnail(item.getId(), thumb.data());
        return toVO(item, used + bytes, null);
    }

    private long checkQuota(UUID userId, int bytes) {
        diaryImages.lockQuota(userId);
        long used = itemMapper.sumAliveBytes(userId) + diaryImages.thumbnailBytes(userId);
        if (used + bytes > props.getQuotaBytes()) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "空间不足：已用 " + humanSize(used) + " / " + humanSize(props.getQuotaBytes()));
        }
        return used;
    }

    private void storeFile(VaultItem item, byte[] bytes) {
        itemMapper.insert(item);
        String storageKey = "v" + item.getId() + ":" + UUID.randomUUID()
                + "." + extOf(item.getOriginalName());
        item.setStorageKey(storageKey);
        itemMapper.updateById(item);
        storage.put(storageKey, bytes);
    }

    // ==================== 列表 / 检索 ====================

    @Override
    @Transactional(readOnly = true)
    public List<VaultItemVO> list(UUID userId, String typeFilter, String category) {
        String prefix = typePrefixOf(typeFilter);
        List<VaultItem> items = itemMapper.selectAliveByUser(userId);
        long used = items.stream().mapToLong(i -> i.getSizeBytes() == null ? 0 : i.getSizeBytes()).sum()
                + diaryImages.thumbnailBytes(userId);
        List<VaultItemVO> result = new ArrayList<>(items.size());
        var diaryRecords = new LinkedHashSet<Long>();
        for (VaultItem item : items) {
            if (isDiary(item) && item.getDiarySavedAt() == null) continue;
            if ((prefix == null || item.getMime().startsWith(prefix))
                    && (category == null || category.isBlank() || category.equalsIgnoreCase(item.getCategory()))) {
                VaultItemVO view = toVO(item, used, null);
                result.add(view);
                if (view.getDiaryRecordId() != null) diaryRecords.add(view.getDiaryRecordId());
            }
        }
        if (!diaryRecords.isEmpty()) {
            Map<Long, DiaryImageAssets.RecordInfo> records = diaryImages.recordInfo(userId, diaryRecords);
            for (VaultItemVO view : result) {
                if (view.getDiaryRecordId() == null) continue;
                DiaryImageAssets.RecordInfo record = records.get(view.getDiaryRecordId());
                if (record == null) {
                    view.setDiaryRecordId(null);
                } else {
                    view.setDiaryTitle(record.title());
                    view.setDiaryDate(record.date());
                }
            }
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public VaultItemVO detail(UUID userId, Long itemId) {
        VaultItem item = requireAlive(itemId, userId);
        VaultItemVO view = toVO(item, null, null);
        if (view.getDiaryRecordId() != null) {
            DiaryImageAssets.RecordInfo record = diaryImages.recordInfo(userId, view.getDiaryRecordId());
            if (record == null) {
                view.setDiaryRecordId(null);
            } else {
                view.setDiaryTitle(record.title());
                view.setDiaryDate(record.date());
            }
        }
        return view;
    }

    @Override
    @Transactional(readOnly = true)
    public DownloadResult thumbnail(UUID userId, Long itemId) {
        VaultItem item = requireAlive(itemId, userId);
        byte[] bytes = diaryImages.thumbnail(userId, itemId);
        if (bytes == null) {
            throw new BusinessException(ResultCode.RECORD_NOT_FOUND, "图片缩略图不存在或已删除");
        }
        VaultItemVO view = toVO(item, null, null);
        view.setMime("image/webp");
        view.setOriginalName("thumbnail.webp");
        return new DownloadResult(view, bytes);
    }

    @Override
    @Transactional(readOnly = true)
    public List<VaultItemVO> find(UUID userId, String query, String type, Integer days) {
        OffsetDateTime since = days != null && days > 0
                ? LocalDate.now(ZONE).minusDays(days).atStartOfDay(ZONE).toOffsetDateTime() : null;
        String prefix = typePrefixOf(type);

        Map<Long, VaultItemVO> hits = new LinkedHashMap<>();

        // ① 精确层：文件名/描述 ILIKE + 词典 term/别名联动（vault×词典咬合点）
        List<String> patterns = new ArrayList<>();
        if (query != null && !query.isBlank()) {
            patterns.add("%" + likeEscape(query.trim()) + "%");
            extendPatternsWithGlossary(userId, query.trim(), patterns);
        }
        if (!patterns.isEmpty()) {
            for (VaultItem item : itemMapper.searchByKeyword(userId, patterns,
                    prefix == null ? null : prefix, prefix, since, props.getFindItemLimit())) {
                if (!isDiary(item)) {
                    hits.putIfAbsent(item.getId(), toVO(item, null, "weak"));
                }
            }
        }

        // ② 语义层：description embedding（无向量/无查询则跳过）
        if (prefix == null || prefix.startsWith("text") || prefix.startsWith("application")) {
            // 文本类才走语义/全文（图片音视频只有 ①③ 的类型窗兜底）
            if (query != null && !query.isBlank()) {
                try {
                    String vector = embedVector(userId, query);
                    for (Chunk c : chunkMapper.searchVaultBySimilarity(userId, vector, props.getFindItemLimit())) {
                        VaultItem item = itemMapper.selectAliveById(c.getVaultItemId(), userId);
                        if (item != null && !isDiary(item) && typeMatch(item, prefix)) {
                            // 内容向量命中 = 强引用
                            hits.putIfAbsent(item.getId(), toVO(item, null, "strong"));
                        }
                    }
                } catch (Exception e) {
                    log.warn("vault 语义层检索失败（降级跳过），用户: {}, 原因: {}", userId, e.getMessage());
                }
            }
        }

        // ③ 兜底层：零 key（无命中且给了时间/类型）按类型+时间窗
        if (hits.isEmpty() && (prefix != null || since != null)) {
            for (VaultItem item : itemMapper.selectByTypeAndWindow(userId, prefix, since, props.getFindItemLimit())) {
                if (!isDiary(item)) {
                    hits.putIfAbsent(item.getId(), toVO(item, null, "vague"));
                }
            }
        }

        return new ArrayList<>(hits.values());
    }

    @Override
    @Transactional(readOnly = true)
    public VaultItemVO recall(UUID userId, Long itemId) {
        return recall(userId, itemId, null);
    }

    @Override
    @Transactional(readOnly = true)
    public VaultItemVO recall(UUID userId, Long itemId, String query) {
        VaultItem item = requireAlive(itemId, userId);
        if (isDiary(item)) {
            throw new BusinessException(ResultCode.RECORD_NOT_FOUND);
        }
        String quote = null;
        if (item.getSourceChunkId() != null) {
            Chunk chunk = chunkMapper.selectById(item.getSourceChunkId());
            if (chunk != null && chunk.getSegment() != null) {
                quote = chunk.getSegment().length() > 160
                        ? chunk.getSegment().substring(0, 160) + "…" : chunk.getSegment();
            }
        }
        Long chunks = chunkMapper.selectCount(new LambdaQueryWrapper<Chunk>()
                .eq(Chunk::getVaultItemId, itemId));
        int chunkCount = chunks == null ? 0 : chunks.intValue();
        // 内容层：带 query → 文件内相似度检索；不带 query → 文档开头概览
        // （"你能看到哪些内容/这份文档写了什么"这类概览型问题没有明确 query，也要有料可答）
        List<Map<String, Object>> quotes = (query == null || query.isBlank())
                ? documentOverview(userId, itemId) : contentQuotes(userId, itemId, query);
        return toVO(item, null, null, quote, chunkCount, quotes);
    }

    /**
     * recall_item 内容问答：该文件全文 chunks 与 query 的相似度 top3 段落
     *
     * <p>embed 失败（Python 服务不在线/配置缺失/超时等任何异常）→ log.warn 返回空列表，
     * recall 本身照常返回（quote/chunkCount 元数据兜底仍在）。</p>
     */
    private List<Map<String, Object>> contentQuotes(UUID userId, Long itemId, String query) {
        List<Map<String, Object>> quotes = new ArrayList<>();
        try {
            String vector = embedVector(userId, query.trim());
            List<Chunk> hits = chunkMapper.searchByItemAndSimilarity(userId, itemId, vector, 3);
            for (Chunk c : hits) {
                String text = c.getSegment() != null && !c.getSegment().isBlank()
                        ? c.getSegment() : c.getContent();
                if (text == null || text.isBlank()) {
                    continue;
                }
                if (text.length() > 500) {
                    text = text.substring(0, 500) + "…";
                }
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("index", quotes.size() + 1);
                q.put("text", text);
                q.put("similarity", c.getSimilarity());
                quotes.add(q);
            }
        } catch (Exception e) {
            log.warn("recall_item 内容检索失败（降级仅元数据/摘录），用户: {}, 文件: {}, 原因: {}",
                    userId, itemId, e.getMessage());
        }
        return quotes;
    }

    /**
     * 文档概览（recall_item 不带 query 时）：全文 chunk 按写入顺序前 3 段（各截 300 字）。
     *
     * <p>"你能看到哪些内容/这份文档写了什么"这类概览型问题没有明确的检索 query，
     * 以前直接跳过内容层 → 模型只能说"我看不到内容本身"。现在给文档开头几段，足够概述。
     * 失败降级为空列表，不影响 recall 的元数据兜底。</p>
     */
    private List<Map<String, Object>> documentOverview(UUID userId, Long itemId) {
        List<Map<String, Object>> overview = new ArrayList<>();
        try {
            List<Chunk> chunks = chunkMapper.selectList(new LambdaQueryWrapper<Chunk>()
                    .eq(Chunk::getVaultItemId, itemId)
                    .orderByAsc(Chunk::getId)
                    .last("LIMIT 8"));
            for (Chunk c : chunks) {
                // keyChunk 是"文件名：描述"元数据行，不是正文（id 比全文 chunk 大，防御性跳过）
                if (c.getMetadata() != null
                        && "true".equals(String.valueOf(c.getMetadata().get("keyChunk")))) {
                    continue;
                }
                String text = c.getSegment() != null && !c.getSegment().isBlank()
                        ? c.getSegment() : c.getContent();
                if (text == null || text.isBlank()) {
                    continue;
                }
                if (text.length() > 300) {
                    text = text.substring(0, 300) + "…";
                }
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("index", overview.size() + 1);
                q.put("text", text);
                overview.add(q);
                if (overview.size() >= 3) {
                    break;
                }
            }
        } catch (Exception e) {
            log.warn("vault 文档概览失败（降级仅元数据/摘录），文件: {}, 原因: {}", itemId, e.getMessage());
        }
        return overview;
    }

    @Override
    @Transactional(readOnly = true)
    public String requireName(UUID userId, Long itemId) {
        VaultItem item = requireAlive(itemId, userId);
        if (isDiary(item)) {
            diaryImages.assertDeletable(userId, itemId);
        }
        return item.getOriginalName();
    }

    // ==================== 下载 / 预览 ====================

    @Override
    @Transactional(readOnly = true)
    public DownloadResult download(UUID userId, Long itemId) {
        return loadFile(userId, itemId);
    }

    @Override
    @Transactional(readOnly = true)
    public DownloadResult preview(UUID userId, Long itemId) {
        return loadFile(userId, itemId);
    }

    private DownloadResult loadFile(UUID userId, Long itemId) {
        VaultItem item = requireAlive(itemId, userId);
        VaultBlob blob = storage.get(item.getStorageKey());
        if (blob == null || blob.getData() == null) {
            throw new BusinessException(ResultCode.RECORD_NOT_FOUND, "文件本体缺失");
        }
        return new DownloadResult(toVO(item, null, null), blob.getData());
    }

    // ==================== 删除 / 补正 ====================

    @Override
    @Transactional
    public void delete(UUID userId, Long itemId) {
        VaultItem item = requireAlive(itemId, userId);
        if (isDiary(item)) {
            diaryImages.deleteUnbound(userId, itemId);
            return;
        }
        // 1. 级联清消化 chunks（FK ON DELETE CASCADE 也会兜底；此处显式删 + 记审计位）
        chunkMapper.delete(new LambdaQueryWrapper<Chunk>().eq(Chunk::getVaultItemId, itemId));
        // 2. 先记删除瞬间（deleted_at 审计位），再做物理删（避免 source_chunk_id FK 因级联顺序报错）
        item.setDeletedAt(OffsetDateTime.now(ZONE));
        // 3. blob 删除
        storage.delete(item.getStorageKey());
        // 4. 物理删除（chunks 已清，source_chunk_id 引用不存在 → 先断开引用再删行）
        itemMapper.deleteById(itemId);
        log.info("vault 硬删除完成，用户: {}, id: {}, name: {}, 删除时刻: {}",
                userId, itemId, item.getOriginalName(), item.getDeletedAt());
    }

    /**
     * 补正描述/分类（高危竞态修复：fix-batch B8）
     *
     * <p>旧实现拿 requireAlive 查出的实体改两字段后 updateById——MP 对非 null 字段
     * <b>全列 SET</b>，与消化线程（DigestService @Async 把 digest_status 置
     * extracted/confirmed/skipped）竞态时会把刚写好的状态覆盖回上传时的旧快照
     * （pending），确认门禁状态丢失。</p>
     *
     * <p>现在改为 LambdaUpdateWrapper 定向更新：只 SET description / category 两列
     * （WHERE id + user_id + deleted_at IS NULL），不碰其他任何列（vault_items 无
     * updated_at 审计列，deleted_at 是删除审计位不在此触碰），与消化线程无共享写集，
     * 竞态窗口归零。</p>
     */
    @Override
    @Transactional
    public VaultItemVO update(UUID userId, Long itemId, String description, String category, Boolean paymentReceipt) {
        VaultItem item = requireAlive(itemId, userId);
        if ((category != null && !category.isBlank()
                && isDiary(item) != DiaryImageAssets.CATEGORY.equalsIgnoreCase(category.trim()))
                || (isDiary(item) && Boolean.TRUE.equals(paymentReceipt))) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "日记图片不能改为其他分类或支付凭证");
        }
        validatePaymentReceipt(item.getMime(), paymentReceipt);
        if (description != null) {
            if (description.length() > 500) {
                throw new BusinessException(ResultCode.PARAM_ERROR, "描述最长 500 字");
            }
            item.setDescription(description.isBlank() ? null : description.trim());
        }
        if (category != null && !category.isBlank()) {
            item.setCategory(category.trim().toLowerCase(Locale.ROOT));
        }
        // 定向更新：写集按用户传入参数收敛——description 传了才 SET（可置 null），category
        // 传了才 SET。不传的列不进写集，连"用旧快照值回写"的窗口也不留
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<VaultItem> wrapper =
                new LambdaUpdateWrapper<VaultItem>()
                        .eq(VaultItem::getId, itemId)
                        .eq(VaultItem::getUserId, userId)
                        .isNull(VaultItem::getDeletedAt);
        if (description != null) {
            wrapper.set(VaultItem::getDescription, item.getDescription());
        }
        if (category != null && !category.isBlank()) {
            wrapper.set(VaultItem::getCategory, item.getCategory());
        }
        if (paymentReceipt != null) {
            item.setPaymentReceipt(paymentReceipt);
            wrapper.set(VaultItem::getPaymentReceipt, paymentReceipt);
        }
        if (description != null || (category != null && !category.isBlank()) || paymentReceipt != null) {
            itemMapper.update(null, wrapper);
        }
        return toVO(item, null, null);
    }

    // ==================== 三档消化（B5/B7：管道在 DigestService 独立 Bean） ====================

    /**
     * 消化入口（兼容保留）：委派 {@link DigestService#digestAsync}（B5 拆分后自调用失效修复）
     */
    @Override
    public void digestAsync(UUID userId, Long itemId) {
        digestService.digestAsync(userId, itemId);
    }

    // ==================== 确认门禁（B7：确认是 embed 的准入条件） ====================

    /**
     * 确认消化（§3.3b 用户定稿）：body {key, description, category}（用户可改后提交）→
     * ① 更新元数据 ② 生成 key chunk（embed=key+description+类型，contentType='note'，挂 vault_item_id）
     * ③ 全文消化 chunks 这时才 embed ④ 状态 → confirmed
     *
     * <p>幂等：已 confirmed 直接返回；embed 失败保持 extracted 可重试（DigestService 内处理）。
     * 图片 Y4 如实口径：digest_status=extracted，描述可空但 F 强制输入。</p>
     */
    @Override
    @Transactional
    public VaultItemVO confirm(UUID userId, Long itemId, String key, String description, String category, Boolean paymentReceipt) {
        VaultItem item = requireAlive(itemId, userId);
        if (isDiary(item) || (category != null && DiaryImageAssets.CATEGORY.equalsIgnoreCase(category.trim()))) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "日记图片仅供查看，不能进入 AI 检索");
        }
        if (key != null && key.length() > 255) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "文件名（key）最长 255 字");
        }
        if (description != null && description.length() > 500) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "描述最长 500 字");
        }
        validatePaymentReceipt(item.getMime(), paymentReceipt);
        if (paymentReceipt != null) {
            itemMapper.update(null, new LambdaUpdateWrapper<VaultItem>()
                    .eq(VaultItem::getId, itemId).eq(VaultItem::getUserId, userId)
                    .isNull(VaultItem::getDeletedAt).set(VaultItem::getPaymentReceipt, paymentReceipt));
            item.setPaymentReceipt(paymentReceipt);
        }
        VaultItem confirmed = digestService.confirmDigest(item, key, description, category);
        return toVO(confirmed, null, null);
    }

    private static void validatePaymentReceipt(String mime, Boolean paymentReceipt) {
        if (Boolean.TRUE.equals(paymentReceipt) && (mime == null || !mime.startsWith("image/"))) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "支付凭证须为图片");
        }
    }

    private static boolean isDiary(VaultItem item) {
        return DiaryImageAssets.CATEGORY.equals(item.getCategory());
    }

    // ==================== 内部工具 ====================

    /**
     * ownership 校验：非本人/已删/不存在一律 4041（不暴露存在性）
     */
    private VaultItem requireAlive(Long itemId, UUID userId) {
        VaultItem item = itemMapper.selectAliveById(itemId, userId);
        if (item == null) {
            throw new BusinessException(ResultCode.RECORD_NOT_FOUND, "资产不存在");
        }
        return item;
    }

    /**
     * original_name 清洗：去路径符号（/ \ .. :）、控制字符、空白归一、255 截断、空名兜底
     */
    public static String sanitizeName(String name) {
        String n = name == null ? "" : name;
        n = n.replace("\\", "/");
        n = n.substring(Math.max(n.lastIndexOf('/') + 1, 0)); // 只留文件名段
        StringBuilder sb = new StringBuilder(n.length());
        for (char c : n.toCharArray()) {
            if (c >= 32 && c != 127 && c != '/' && c != ':' && c != '"' && c != '\'' && c != '<' && c != '>' && c != '|') {
                sb.append(c);
            }
        }
        n = sb.toString().trim();
        while (n.contains("..")) {
            n = n.replace("..", ".");
        }
        if (n.isBlank()) {
            n = "unnamed";
        }
        return n.length() > 255 ? n.substring(0, 255) : n;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 计算失败", e);
        }
    }

    private static String likeEscape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return (b == null || b.isBlank()) ? null : b.trim();
    }

    private static String guessCategory(String mime) {
        if (mime == null) {
            return "note";
        }
        if (mime.startsWith("image/")) {
            return "note";
        }
        if (mime.startsWith("audio/")) {
            return "note";
        }
        if (mime.equals("application/pdf") || mime.startsWith("application/vnd") || mime.startsWith("text/")) {
            return "learning"; // 文档默认学习资料（用户可在资产页改）
        }
        return "note";
    }

    /**
     * mime → 前端筛选大类
     */
    public static String kindOf(String mime) {
        if (mime == null) {
            return "document";
        }
        if (mime.startsWith("image/")) {
            return "image";
        }
        if (mime.startsWith("audio/")) {
            return "audio";
        }
        return "document";
    }

    /**
     * mime → 简短文件类型（前端图标 key）
     */
    public static String fileTypeOf(String mime) {
        if (mime == null) {
            return "file";
        }
        return switch (mime) {
            case "application/pdf" -> "pdf";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
            case "text/plain" -> "txt";
            case "text/markdown" -> "md";
            case "text/csv" -> "csv";
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            case "audio/mpeg" -> "mp3";
            case "audio/wav" -> "wav";
            default -> mime.startsWith("audio/") ? "m4a" : "file";
        };
    }

    /**
     * 前端筛选参数 → mime 前缀
     */
    private static String typePrefixOf(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        return switch (type.trim().toLowerCase(Locale.ROOT)) {
            case "document", "doc", "docs" -> null; // 文档类是 mime 异质集合，用 mime IN 语义在 filter 阶段处理
            case "image", "images" -> "image/";
            case "audio" -> "audio/";
            default -> null;
        };
    }

    private static boolean typeMatch(VaultItem item, String prefix) {
        return prefix == null || item.getMime().startsWith(prefix);
    }

    private static String extOf(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "bin";
        return ext.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1fGB", bytes / 1024.0 / 1024 / 1024);
        }
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.ROOT, "%.1fMB", bytes / 1024.0 / 1024);
        }
        if (bytes >= 1024L) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return bytes + "B";
    }

    /**
     * 词典联动（精确层关键词扩展）：查 confirmed 词典里命中 query 的词条，把 term/别名并入 pattern。
     * 词典失败静默——vault 检索不依赖词典存活。
     */
    private void extendPatternsWithGlossary(UUID userId, String query, List<String> patterns) {
        try {
            for (UserTerm term : termMapper.selectConfirmedTop(userId, 30)) {
                if (term.getTerm() != null && query.contains(term.getTerm())) {
                    patterns.add("%" + likeEscape(term.getTerm()) + "%");
                }
                if (term.getAliases() != null) {
                    for (String alias : term.getAliases()) {
                        if (alias != null && !alias.isBlank() && query.contains(alias)) {
                            patterns.add("%" + likeEscape(alias) + "%");
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("vault 精确层词典联动跳过: {}", e.getMessage());
        }
    }

    private String embedVector(UUID userId, String query) {
        EmbeddingProto.EmbedResponse embed = aiGrpcClient.embed(userId, query);
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embed.getVectorCount(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(embed.getVector(i));
        }
        return sb.append(']').toString();
    }

    private VaultItemVO toVO(VaultItem item, Long quotaUsed, String matchLayer) {
        return toVO(item, quotaUsed, matchLayer, null, null, null);
    }

    private VaultItemVO toVO(VaultItem item, Long quotaUsed, String matchLayer, String quote, Integer chunkCount) {
        return toVO(item, quotaUsed, matchLayer, quote, chunkCount, null);
    }

    private VaultItemVO toVO(VaultItem item, Long quotaUsed, String matchLayer,
                             String quote, Integer chunkCount, List<Map<String, Object>> quotes) {
        return VaultItemVO.builder()
                .id(item.getId())
                .originalName(item.getOriginalName())
                .sizeBytes(item.getSizeBytes())
                .mime(item.getMime())
                .fileType(fileTypeOf(item.getMime()))
                .kind(kindOf(item.getMime()))
                .category(item.getCategory())
                .paymentReceipt(item.getPaymentReceipt())
                .diaryImageId(isDiary(item) ? String.valueOf(item.getId()) : null)
                .diaryRecordId(item.getDiaryRecordId())
                .hasThumbnail(isDiary(item) ? true : null)
                .diaryInDraft(isDiary(item) ? item.getDiaryProposalId() != null : null)
                .diarySaved(isDiary(item) ? item.getDiarySavedAt() != null : null)
                .description(item.getDescription())
                .digestStatus(item.getDigestStatus())
                .quotaUsedBytes(quotaUsed)
                .quotaBytes(props.getQuotaBytes())
                .createdAt(item.getCreatedAt())
                .matchLayer(matchLayer)
                .quote(quote)
                .quotes(quotes)
                .digestChunkCount(chunkCount)
                .build();
    }
}
