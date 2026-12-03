package com.zdan.paimengaicodemother.mapper;

import com.mybatisflex.core.BaseMapper;
import com.zdan.paimengaicodemother.model.entity.App;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 应用 映射层。
 *
 * @author LXH
 */
public interface AppMapper extends BaseMapper<App> {
    @Insert("""
            INSERT INTO public.app_source_workspace(app_id, owner_id, repository_id)
            VALUES (#{appId}, #{ownerId}, CAST(#{repositoryId} AS uuid))
            """)
    int insertSourceWorkspace(@Param("appId") long appId, @Param("ownerId") long ownerId,
                              @Param("repositoryId") String repositoryId);

    @Update("""
            UPDATE user_image_attachment SET app_id = #{appId}
            WHERE id = #{imageId} AND user_id = #{userId} AND (app_id IS NULL OR app_id = #{appId})
            """)
    int bindImage(@Param("imageId") long imageId, @Param("userId") long userId, @Param("appId") long appId);
}
