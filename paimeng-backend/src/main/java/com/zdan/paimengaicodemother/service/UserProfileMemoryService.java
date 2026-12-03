package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.agent.AgentMemory;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class UserProfileMemoryService {
    private static final String ACTIVE_USER = " FROM public.\"user\" WHERE id = ? AND \"isDelete\" = 0";
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,19}");
    private static final Pattern BLANK = Pattern.compile("\\p{IsWhite_Space}*");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public UserProfileMemoryService(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public Memories read(long userId) {
        return requireUser(jdbc.query("""
                SELECT "agUserPreference", "agUserPreferenceVersion", "agUserPortrait", "agUserPortraitVersion"
                """ + ACTIVE_USER, (row, index) -> new Memories(
                new Document(row.getString(1), Long.toString(row.getLong(2))),
                new Document(row.getString(3), Long.toString(row.getLong(4)))), userId));
    }

    public SavedMemory save(long userId, String region, String text, String baseVersion) {
        String column = columnFor(region);
        long expectedVersion = parseVersion(baseVersion);
        if (!AgentMemory.Document.validText(text)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "记忆内容必须是有效文本，每段最多 4096 字节");
        }
        String savedText = BLANK.matcher(text).matches() ? "" : text;

        return transactions.execute(status -> {
            long currentVersion = requireUser(jdbc.query(
                    "SELECT \"%sVersion\"".formatted(column) + ACTIVE_USER + " FOR UPDATE",
                    (row, index) -> row.getLong(1), userId));
            if (expectedVersion > currentVersion) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "记忆版本无效，请重新加载");
            }
            if (currentVersion == Long.MAX_VALUE) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "记忆版本已达上限");
            }
            long nextVersion = currentVersion + 1;
            jdbc.update("""
                    UPDATE public."user" SET "%s" = ?, "%sVersion" = ?
                    WHERE id = ? AND "isDelete" = 0
                    """.formatted(column, column), savedText, nextVersion, userId);
            return new SavedMemory(savedText, Long.toString(nextVersion), expectedVersion < currentVersion);
        });
    }

    private static String columnFor(String region) {
        if (AgentMemory.Region.USER_PREFERENCE.wireValue().equals(region)) {
            return "agUserPreference";
        }
        if (AgentMemory.Region.USER_PORTRAIT.wireValue().equals(region)) {
            return "agUserPortrait";
        }
        throw new BusinessException(ErrorCode.PARAMS_ERROR, "未知的个人记忆区域");
    }

    private static long parseVersion(String value) {
        if (value != null && VERSION.matcher(value).matches()) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                // 19 位数字仍可能超出 BIGINT 范围。
            }
        }
        throw new BusinessException(ErrorCode.PARAMS_ERROR, "记忆版本无效，请重新加载");
    }

    private static <T> T requireUser(List<T> rows) {
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        }
        return rows.getFirst();
    }

    public record Document(String text, String version) {
    }

    public record Memories(Document userPreference, Document userPortrait) {
    }

    public record SavedMemory(String text, String version, boolean overwritten) {
    }
}
