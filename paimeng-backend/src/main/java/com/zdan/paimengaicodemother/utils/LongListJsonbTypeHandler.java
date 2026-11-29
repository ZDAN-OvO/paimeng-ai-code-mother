package com.zdan.paimengaicodemother.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.mybatisflex.core.handler.JacksonTypeHandler;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

public class LongListJsonbTypeHandler extends BaseTypeHandler<List<Long>> {
    private static final TypeReference<List<Long>> IDS = new TypeReference<>() { };

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, List<Long> ids, JdbcType jdbcType)
            throws SQLException {
        try {
            statement.setObject(index, JacksonTypeHandler.getObjectMapper()
                    .writeValueAsString(ids.stream().map(String::valueOf).toList()), Types.OTHER);
        } catch (JsonProcessingException error) {
            throw new SQLException("无法保存图片 ID", error);
        }
    }

    @Override
    public List<Long> getNullableResult(ResultSet resultSet, String column) throws SQLException {
        return read(resultSet.getString(column));
    }

    @Override
    public List<Long> getNullableResult(ResultSet resultSet, int column) throws SQLException {
        return read(resultSet.getString(column));
    }

    @Override
    public List<Long> getNullableResult(CallableStatement statement, int column) throws SQLException {
        return read(statement.getString(column));
    }

    public static List<Long> read(String json) throws SQLException {
        if (json == null) {
            return null;
        }
        try {
            return JacksonTypeHandler.getObjectMapper().readValue(json, IDS);
        } catch (JsonProcessingException error) {
            throw new SQLException("无法读取图片 ID", error);
        }
    }
}
