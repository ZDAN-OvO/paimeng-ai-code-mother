package com.zdan.paimengaicodemother.service;

import com.mybatisflex.core.keygen.impl.SnowFlakeIDKeyGenerator;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.mapper.UserImageAttachmentMapper;
import com.zdan.paimengaicodemother.model.entity.UserImageAttachment;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.utils.ImageHeaderInspector;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Slf4j
@Service
public class ChatImageService {
    public static final String IMAGE_ONLY_PROMPT = "请参考我上传的图片生成网页。";
    private static final DateTimeFormatter KEY_DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private final CosManager cos;
    private final UserImageAttachmentMapper images;
    private final SnowFlakeIDKeyGenerator ids = new SnowFlakeIDKeyGenerator();

    public ChatImageService(CosManager cos, UserImageAttachmentMapper images) {
        this.cos = cos;
        this.images = images;
    }

    public ChatImageVO upload(long userId, MultipartFile file) {
        if (file.isEmpty() || file.getSize() > ImageHeaderInspector.MAX_BYTES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择 5MB 以内的图片");
        }
        Path temporary = null;
        try (InputStream stream = file.getInputStream()) {
            byte[] bytes = stream.readNBytes(ImageHeaderInspector.MAX_BYTES + 1);
            var header = ImageHeaderInspector.inspect(bytes);
            temporary = Files.createTempFile("paimeng-chat-image-", ".upload");
            Files.write(temporary, bytes);
            String key = "chat-attachments/" + KEY_DATE.format(LocalDate.now(ZoneOffset.UTC))
                    + "/" + UUID.randomUUID() + "." + header.extension();
            var image = new UserImageAttachment(ids.nextId(), userId, null, key, null, null, null,
                    header.mimeType(), bytes.length, header.width(), header.height());
            cos.uploadPrivate(key, temporary.toFile(), image.mimeType());
            images.insert(image);
            return ChatImageVO.of(image);
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "暂时无法保存图片，请稍后重试");
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException error) {
                    log.warn("图片上传临时文件清理失败");
                }
            }
        }
    }

    public UserImageAttachment owned(long userId, long imageId) {
        return images.owned(imageId, userId);
    }

    public InputStream open(UserImageAttachment image) {
        return cos.openPrivate(image.objectKey());
    }

    public static List<Long> resolveImageIds(List<Long> imageIds) {
        if (imageIds == null) {
            return List.of();
        }
        if (imageIds.size() > 20 || imageIds.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "图片 ID 无效或超过 20 张");
        }
        return imageIds.stream().distinct().toList();
    }
}
