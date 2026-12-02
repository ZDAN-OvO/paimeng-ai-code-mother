package com.zdan.paimengaicodemother.mapper;

import com.mybatisflex.core.BaseMapper;
import com.zdan.paimengaicodemother.model.entity.User;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 用户 映射层
 *
 * @author LXH
 */
public interface UserMapper extends BaseMapper<User> {

    @Update("""
            UPDATE public."user"
            SET "userPassword" = #{newHash}, "credentialVersion" = #{newVersion}
            WHERE id = #{userId} AND "isDelete" = 0
              AND "userPassword" = #{verifiedHash} AND "credentialVersion" = #{verifiedVersion}
            """)
    int replaceCredentials(@Param("userId") long userId, @Param("verifiedHash") String verifiedHash,
                           @Param("verifiedVersion") long verifiedVersion, @Param("newHash") String newHash,
                           @Param("newVersion") long newVersion);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM public."user"
                WHERE id = #{userId} AND "isDelete" = 0 AND "credentialVersion" = #{version}
            )
            """)
    boolean isCredentialVersionCurrent(@Param("userId") long userId, @Param("version") long version);
}
