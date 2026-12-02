package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.model.vo.LoginUserVO;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ProfileService {
    private static final int MAX_NAME_GRAPHEMES = 20;
    private static final int MAX_NAME_CODE_POINTS = 256;
    private static final Pattern GRAPHEME = Pattern.compile("\\X");
    private static final Pattern VISIBLE_CHARACTER = Pattern.compile("[\\p{L}\\p{N}\\p{P}\\p{S}]");
    // 保留文字和表情使用的连接符，以及黑旗表情的地区标签。
    private static final Pattern EMOJI_TAG_FLAG = Pattern.compile("\\x{1F3F4}[\\x{E0061}-\\x{E007A}]+\\x{E007F}");
    private static final Pattern INVALID_NAME_CHARACTER =
            Pattern.compile("[\\p{Cc}\\p{Cs}]|(?![\\u200C\\u200D])\\p{Cf}");
    private static final BeanPropertyRowMapper<LoginUserVO> LOGIN_USER =
            BeanPropertyRowMapper.newInstance(LoginUserVO.class);
    private static final String UPDATE_PROFILE = """
            UPDATE "user" SET "userName" = ?%s
            WHERE id = ? AND "isDelete" = 0
            RETURNING id, "userAccount", "userName", "userAvatar", "userProfile", "userRole", "createTime"
            """;

    private final JdbcTemplate jdbc;
    private final CosManager cos;
    private final TransactionTemplate transactions;

    public ProfileService(DataSource dataSource, CosManager cos) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.cos = cos;
        // 由 JDBC 报告提交和回滚故障，避免把提交结果不明误作回滚。
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public LoginUserVO save(long userId, String userName, String avatarMode, MultipartFile file) {
        String name = normalizeName(userName);
        AvatarMode mode = AvatarMode.parse(avatarMode);
        if ((mode == AvatarMode.UPLOAD) != (file != null)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "仅更换头像时需要上传一张裁剪图片");
        }
        if (mode != AvatarMode.UPLOAD) {
            return transactions.execute(status -> updateProfile(userId, name, mode, null));
        }

        byte[] avatar = ProfileAvatar.read(file);
        String key = "avatars/" + UUID.randomUUID() + ".png";
        String url = cos.publicUrl(key);
        var outcome = new AvatarWriteOutcome();
        try {
            cos.uploadPublic(key, avatar, ProfileAvatar.PNG);
            return transactions.execute(status -> {
                outcome.track();
                return updateProfile(userId, name, mode, url);
            });
        } catch (RuntimeException | Error failure) {
            if (!outcome.safeToDelete) {
                throw new IllegalStateException("无法确认本次头像是否已保存，键为 " + key, failure);
            }
            try {
                cos.deletePublic(key);
            } catch (RuntimeException cleanupFailure) {
                cleanupFailure.addSuppressed(failure);
                throw new IllegalStateException("无法清理本次上传的头像，键为 " + key, cleanupFailure);
            }
            throw failure;
        }
    }

    private LoginUserVO updateProfile(long userId, String name, AvatarMode mode, String avatarUrl) {
        // 在同一条语句读取写入结果，并行的 KEEP 不会覆盖另一请求保存的头像。
        var updated = mode == AvatarMode.KEEP
                ? jdbc.query(UPDATE_PROFILE.formatted(""), LOGIN_USER, name, userId)
                : jdbc.query(UPDATE_PROFILE.formatted(", \"userAvatar\" = ?"), LOGIN_USER, name, avatarUrl, userId);
        if (updated.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        }
        return updated.getFirst();
    }

    static String normalizeName(String value) {
        if (value == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请输入昵称");
        }
        int start = 0;
        int end = value.length();
        while (start < end && isTrimSpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isTrimSpace(value.charAt(end - 1))) {
            end--;
        }
        String name = value.substring(start, end);
        if (name.codePointCount(0, name.length()) > MAX_NAME_CODE_POINTS) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "昵称超出存储长度，请缩短后重试");
        }
        if (INVALID_NAME_CHARACTER.matcher(EMOJI_TAG_FLAG.matcher(name).replaceAll("")).find()
                || !VISIBLE_CHARACTER.matcher(name).find()
                || GRAPHEME.matcher(name).results().limit(MAX_NAME_GRAPHEMES + 1).count() > MAX_NAME_GRAPHEMES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "昵称须包含 1 到 20 个可见字符");
        }
        return name;
    }

    private static boolean isTrimSpace(char value) {
        // 与浏览器 String.trim() 使用同一组首尾空白。
        return Character.getType(value) == Character.SPACE_SEPARATOR
                || (value >= '\t' && value <= '\r') || value == '\u2028' || value == '\u2029' || value == '\ufeff';
    }

    private enum AvatarMode {
        KEEP, UPLOAD, DEFAULT;

        private static AvatarMode parse(String value) {
            if (value != null) {
                try {
                    return valueOf(value);
                } catch (IllegalArgumentException ignored) {
                    // 由下方统一报告非法模式。
                }
            }
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择有效的头像模式");
        }
    }

    private static final class AvatarWriteOutcome implements TransactionSynchronization {
        private boolean safeToDelete = true;

        private void track() {
            TransactionSynchronizationManager.registerSynchronization(this);
            safeToDelete = false;
        }

        @Override
        public void afterCompletion(int status) {
            // 连接在提交途中断开时，数据库可能已引用这张头像。
            safeToDelete = status == STATUS_ROLLED_BACK;
        }
    }
}
