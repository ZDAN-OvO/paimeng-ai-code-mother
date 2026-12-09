package com.zdan.paimengaicodemother.mapper;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.entity.UserImageAttachment;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class UserImageAttachmentMapper {
    private static final String BINDABLE = "id = ? AND user_id = ? AND (app_id IS NULL OR app_id = ?)";
    private static final RowMapper<UserImageAttachment> IMAGE = (row, number) -> {
        var publishedAt = row.getObject("published_at", OffsetDateTime.class);
        return new UserImageAttachment(row.getLong("id"), row.getLong("user_id"), row.getObject("app_id", Long.class),
                row.getString("object_key"), row.getString("public_object_key"), row.getString("public_url"),
                publishedAt == null ? null : publishedAt.toInstant(), row.getString("mime_type"),
                row.getInt("size_bytes"), row.getInt("width"), row.getInt("height"));
    };

    private final JdbcTemplate jdbc;

    public UserImageAttachmentMapper(DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
    }

    public void insert(UserImageAttachment image) {
        jdbc.update("""
                INSERT INTO user_image_attachment (id, user_id, object_key, mime_type, size_bytes, width, height)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, image.id(), image.userId(), image.objectKey(), image.mimeType(),
                image.sizeBytes(), image.width(), image.height());
    }

    public UserImageAttachment owned(long id, long userId) {
        return requireImage(jdbc.query("SELECT * FROM user_image_attachment WHERE id = ? AND user_id = ?",
                IMAGE, id, userId));
    }

    public static void checkBindable(JdbcTemplate jdbc, List<Long> ids, long userId, long appId) {
        for (long id : ids) {
            requireImage(jdbc.query("SELECT * FROM user_image_attachment WHERE " + BINDABLE, IMAGE, id, userId, appId));
        }
    }

    // 调用方提供事务中的连接，按固定顺序锁定图片，响应保持用户选择顺序。
    public static List<UserImageAttachment> bind(JdbcTemplate jdbc, List<Long> ids, long userId, long appId) {
        var images = new HashMap<Long, UserImageAttachment>();
        for (long id : ids.stream().sorted().toList()) {
            images.put(id, requireImage(jdbc.query("""
                    UPDATE user_image_attachment SET app_id = ?
                    WHERE %s
                    RETURNING *
                    """.formatted(BINDABLE), IMAGE, appId, id, userId, appId)));
        }
        var result = new ArrayList<UserImageAttachment>(ids.size());
        for (long id : ids) {
            result.add(images.get(id));
        }
        return result;
    }

    public static UserImageAttachment bound(JdbcTemplate jdbc, long id, long userId, long appId) {
        return requireImage(jdbc.query("""
                SELECT * FROM user_image_attachment WHERE id = ? AND user_id = ? AND app_id = ?
                """, IMAGE, id, userId, appId));
    }

    public static void reserve(JdbcTemplate jdbc, long id, String objectKey, String url) {
        jdbc.update("""
                UPDATE user_image_attachment SET public_object_key = ?, public_url = ?
                WHERE id = ? AND public_object_key IS NULL
                """, objectKey, url, id);
    }

    public static void published(JdbcTemplate jdbc, long id) {
        jdbc.update("""
                UPDATE user_image_attachment SET published_at = clock_timestamp()
                WHERE id = ? AND published_at IS NULL
                """, id);
    }

    private static UserImageAttachment requireImage(List<UserImageAttachment> images) {
        if (images.isEmpty()) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "图片不存在、无权访问或已绑定其他应用");
        }
        return images.getFirst();
    }
}
