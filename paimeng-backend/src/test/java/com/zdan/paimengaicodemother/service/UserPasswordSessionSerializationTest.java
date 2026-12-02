package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.model.entity.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class UserPasswordSessionSerializationTest {
    @TempDir
    Path temp;

    @Test
    void readsBothUserFormatsWithTheRedisSessionSerializer() throws Exception {
        // 分离类加载器，模拟滚动发布期间进程各自的 User 类定义。
        Path source = temp.resolve("User.java");
        Files.writeString(source, """
                package com.zdan.paimengaicodemother.model.entity;
                import java.io.Serializable;
                import java.time.LocalDateTime;
                public class User implements Serializable {
                    private static final long serialVersionUID = 1L;
                    public Long id;
                    public String userAccount, userPassword, userName, userAvatar, userProfile, userRole;
                    public LocalDateTime editTime, createTime, updateTime;
                    public Integer isDelete;
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", temp.toString(), source.toString())).isZero();
        try (var oldClasses = new URLClassLoader(new URL[]{temp.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> oldUserClass = oldClasses.loadClass(User.class.getName());
            Object oldUser = oldUserClass.getConstructor().newInstance();
            oldUserClass.getField("id").set(oldUser, 42L);
            oldUserClass.getField("userAccount").set(oldUser, "legacy-account-fixture");
            oldUserClass.getField("userPassword").set(oldUser, "legacy-digest-fixture");
            var legacyRedis = new JdkSerializationRedisSerializer(oldClasses);
            var currentRedis = new JdkSerializationRedisSerializer();

            User loadedByCurrent = (User) currentRedis.deserialize(legacyRedis.serialize(oldUser));
            assertThat(loadedByCurrent.getId()).isEqualTo(42L);
            assertThat(loadedByCurrent.getCredentialVersion()).isNull();

            byte[] currentSession = currentRedis.serialize(User.builder().id(42L).credentialVersion(0L).build());
            Object loadedByLegacy = legacyRedis.deserialize(currentSession);
            assertThat(loadedByLegacy.getClass()).isEqualTo(oldUserClass);
            assertThat(oldUserClass.getField("id").get(loadedByLegacy)).isEqualTo(42L);
            assertThat(oldUserClass.getField("userAccount").get(loadedByLegacy)).isNull();
            assertThat(oldUserClass.getField("userPassword").get(loadedByLegacy)).isNull();
        }
    }
}
