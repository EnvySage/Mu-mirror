package org.xianshen.mumirrorb.vault;

import org.springframework.web.multipart.MultipartFile;
import org.xianshen.mumirrorb.common.enums.ResultCode;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class DiaryImageFile {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final int BIG_LIMIT = 2 * 1024 * 1024;
    private static final int THUMB_LIMIT = 300 * 1024;

    private DiaryImageFile() { }

    public static Image read(MultipartFile part, boolean thumbnail) throws IOException {
        if (part == null || part.isEmpty()) {
            throw invalid(thumbnail ? "缺少日记图片缩略图" : "日记图片为空");
        }
        int sizeLimit = thumbnail ? THUMB_LIMIT : BIG_LIMIT;
        if (part.getSize() > sizeLimit) {
            throw invalid(thumbnail ? "日记图片缩略图不能超过 300 KB" : "日记图片不能超过 2 MB");
        }
        byte[] bytes = part.getBytes();
        String mime = FileTypeDetector.detect(bytes, null);
        if (mime == null || !mime.equalsIgnoreCase(part.getContentType())
                || (!mime.equals("image/webp") && (thumbnail || !mime.equals("image/png")))) {
            throw invalid(thumbnail ? "日记图片缩略图须为 WebP" : "日记图片须为 PNG 或 WebP");
        }
        int limit = thumbnail ? 400 : 2048;
        Dimensions bounds = mime.equals("image/png") ? pngDimensions(bytes) : webpDimensions(bytes);
        if (bounds == null || bounds.width() <= 0 || bounds.height() <= 0
                || bounds.width() > limit || bounds.height() > limit) {
            throw invalid("日记图片格式无效或长边超过 " + limit + " 像素");
        }
        return new Image(mime, bytes);
    }

    private static Dimensions pngDimensions(byte[] bytes) {
        if (bytes.length < 33 || !Arrays.equals(PNG, Arrays.copyOf(bytes, PNG.length))
                || bigInt(bytes, 8) != 13 || !tag(bytes, 12, "IHDR")) {
            return null;
        }
        return new Dimensions(bigInt(bytes, 16), bigInt(bytes, 20));
    }

    private static Dimensions webpDimensions(byte[] bytes) {
        if (bytes.length < 20 || littleInt(bytes, 4) != bytes.length - 8) {
            return null;
        }
        Dimensions canvas = null;
        boolean bitmapPresent = false;
        for (int offset = 12; offset + 8 <= bytes.length; ) {
            int length = littleInt(bytes, offset + 4);
            int start = offset + 8;
            if (length < 0 || length > bytes.length - start - (length & 1)) {
                return null;
            }
            Dimensions bitmap = null;
            if (tag(bytes, offset, "VP8X")) {
                if (length != 10 || (bytes[start] & 0x02) != 0) {
                    return null;
                }
                canvas = new Dimensions(1 + little24(bytes, start + 4), 1 + little24(bytes, start + 7));
            } else if (tag(bytes, offset, "VP8L") && length >= 5 && bytes[start] == 0x2f) {
                int packed = littleInt(bytes, start + 1);
                bitmap = new Dimensions(1 + (packed & 0x3fff), 1 + ((packed >>> 14) & 0x3fff));
            } else if (tag(bytes, offset, "VP8 ") && length >= 10 && (bytes[start] & 1) == 0
                    && (bytes[start + 3] & 0xff) == 0x9d && bytes[start + 4] == 1 && bytes[start + 5] == 0x2a) {
                bitmap = new Dimensions(little16(bytes, start + 6) & 0x3fff, little16(bytes, start + 8) & 0x3fff);
            } else if (tag(bytes, offset, "ANIM") || tag(bytes, offset, "ANMF")) {
                return null;
            }
            if (bitmap != null) {
                if (bitmapPresent || (canvas != null && !canvas.equals(bitmap))) {
                    return null;
                }
                canvas = bitmap;
                bitmapPresent = true;
            }
            offset = start + length + (length & 1);
        }
        return bitmapPresent ? canvas : null;
    }

    private static boolean tag(byte[] bytes, int offset, String name) {
        return name.equals(new String(bytes, offset, 4, StandardCharsets.US_ASCII));
    }

    private static int little16(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
    }

    private static int little24(byte[] bytes, int offset) {
        return little16(bytes, offset) | ((bytes[offset + 2] & 0xff) << 16);
    }

    private static int littleInt(byte[] bytes, int offset) {
        return little24(bytes, offset) | ((bytes[offset + 3] & 0xff) << 24);
    }

    private static int bigInt(byte[] bytes, int offset) {
        return Integer.reverseBytes(littleInt(bytes, offset));
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ResultCode.PARAM_ERROR, message);
    }

    public record Image(String mime, byte[] data) { }

    private record Dimensions(int width, int height) { }
}
