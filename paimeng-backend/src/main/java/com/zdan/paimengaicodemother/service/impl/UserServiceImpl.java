package com.zdan.paimengaicodemother.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.mybatisflex.core.query.QueryColumn;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.spring.service.impl.ServiceImpl;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.ThrowUtils;
import com.zdan.paimengaicodemother.mapper.UserMapper;
import com.zdan.paimengaicodemother.model.dto.user.UserQueryRequest;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.enums.UserRoleEnum;
import com.zdan.paimengaicodemother.model.vo.LoginUserVO;
import com.zdan.paimengaicodemother.model.vo.UserVO;
import com.zdan.paimengaicodemother.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.zdan.paimengaicodemother.constant.UserConstant.USER_LOGIN_STATE;
import static com.zdan.paimengaicodemother.service.impl.PostgresQueryConditions.containsIgnoringCase;
import static com.zdan.paimengaicodemother.service.impl.PostgresQueryConditions.equalIgnoringCaseAndTrailingSpaces;

/**
 * 用户 服务层实现
 *
 * @author LXH
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements UserService {

    private static final Set<String> SORTABLE_FIELDS = Set.of(
            "id", "userAccount", "userName", "userAvatar", "userProfile", "userRole",
            "createTime", "editTime", "updateTime");

    private final WriteBarrier writeBarrier;
    private final boolean argon2WritesEnabled;

    public UserServiceImpl(WriteBarrier writeBarrier,
                           @Value("${paimeng.auth.argon2-writes-enabled:false}") boolean argon2WritesEnabled) {
        this.writeBarrier = writeBarrier;
        this.argon2WritesEnabled = argon2WritesEnabled;
    }

    @Override
    public QueryWrapper getQueryWrapper(UserQueryRequest userQueryRequest) {
        if (userQueryRequest == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请求参数为空");
        }
        Long id = userQueryRequest.getId();
        String userAccount = userQueryRequest.getUserAccount();
        String userName = userQueryRequest.getUserName();
        String userProfile = userQueryRequest.getUserProfile();
        String userRole = userQueryRequest.getUserRole();
        String sortField = userQueryRequest.getSortField();
        String sortOrder = userQueryRequest.getSortOrder();
        QueryWrapper queryWrapper = QueryWrapper.create()
                .eq(User::getId, id)
                .and(equalIgnoringCaseAndTrailingSpaces("userRole", userRole))
                .and(containsIgnoringCase("userAccount", userAccount))
                .and(containsIgnoringCase("userName", userName))
                .and(containsIgnoringCase("userProfile", userProfile));
        if (StrUtil.isNotBlank(sortField)) {
            ThrowUtils.throwIf(!SORTABLE_FIELDS.contains(sortField), ErrorCode.PARAMS_ERROR, "用户排序字段非法");
            queryWrapper.orderBy(new QueryColumn(sortField), "ascend".equals(sortOrder));
        }
        return queryWrapper;
    }

    @Override
    public List<UserVO> getUserVOList(List<User> userList) {
        if (CollUtil.isEmpty(userList)) {
            return new ArrayList<>();
        }
        return userList.stream().map(this::getUserVO).collect(Collectors.toList());
    }

    @Override
    public UserVO getUserVO(User user) {
        if (user == null) {
            return null;
        }
        UserVO userVO = new UserVO();
        BeanUtil.copyProperties(user, userVO);
        return userVO;
    }

    @Override
    public boolean userLogout(HttpServletRequest request) {
        // 先判断是否已登录
        Object userObj = request.getSession().getAttribute(USER_LOGIN_STATE);
        if (userObj == null) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "未登录");
        }
        // 移除登录态
        request.getSession().removeAttribute(USER_LOGIN_STATE);
        return true;
    }

    @Override
    public User getLoginUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(USER_LOGIN_STATE) instanceof User sessionUser)
                || sessionUser.getId() == null) {
            throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        }
        // 旧版本写入的 User 缺少凭据版本，按 0 校验。
        long sessionVersion = sessionUser.getCredentialVersion() == null ? 0 : sessionUser.getCredentialVersion();
        User currentUser = getById(sessionUser.getId());
        if (currentUser == null || currentUser.getCredentialVersion() != sessionVersion) {
            throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        }
        return currentUser;
    }

    @Override
    public boolean isCredentialVersionCurrent(long userId, long version) {
        return mapper.isCredentialVersionCurrent(userId, version);
    }

    @Override
    public LoginUserVO userLogin(String userAccount, String userPassword, HttpServletRequest request) {
        // 1. 校验
        if (StrUtil.hasBlank(userAccount, userPassword)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参数为空");
        }
        if (userAccount.length() < 4) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "账号错误");
        }
        if (userPassword.length() < 8) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "密码错误");
        }
        QueryWrapper queryWrapper = QueryWrapper.create()
                .where(equalIgnoringCaseAndTrailingSpaces("userAccount", userAccount));
        User user = mapper.selectOneByQuery(queryWrapper);
        requirePassword(user, userPassword, "用户不存在或密码错误");
        if (argon2WritesEnabled && PasswordHashes.isLegacy(user.getUserPassword()) && !upgradeLegacyHash(user, userPassword)) {
            // 格式升级也可能输给改密。重新读取和验证，避免签发未经验证的版本。
            user = getById(user.getId());
            requirePassword(user, userPassword, "用户不存在或密码错误");
        }
        ThrowUtils.throwIf(!isCredentialVersionCurrent(user.getId(), user.getCredentialVersion()),
                ErrorCode.PARAMS_ERROR, "用户不存在或密码错误");
        request.getSession().setAttribute(USER_LOGIN_STATE,
                User.builder().id(user.getId()).credentialVersion(user.getCredentialVersion()).build());
        return getLoginUserVO(user);
    }

    private boolean upgradeLegacyHash(User user, String rawPassword) {
        try {
            return writeBarrier.write("UserService.upgradeLegacyHash", () ->
                    replaceCredentials(user, PasswordHashes.argon2Hash(rawPassword), user.getCredentialVersion()));
        } catch (WriteBarrier.Paused paused) {
            // 停写期间仍允许登录，只暂缓迁移哈希。
            return true;
        }
    }

    @Override
    public boolean changePassword(String currentPassword, String newPassword, String confirmPassword,
                                  HttpServletRequest request) {
        User user = getLoginUser(request);
        ThrowUtils.throwIf(!argon2WritesEnabled, ErrorCode.OPERATION_ERROR, "暂未开放修改密码");
        ThrowUtils.throwIf(StrUtil.isBlank(currentPassword), ErrorCode.PARAMS_ERROR, "请输入当前密码");
        validateNewPassword(newPassword, confirmPassword);
        requirePassword(user, currentPassword, "当前密码错误");
        ThrowUtils.throwIf(newPassword.equals(currentPassword), ErrorCode.PARAMS_ERROR, "新密码不能与当前密码相同");
        long verifiedVersion = user.getCredentialVersion();
        String newHash = PasswordHashes.argon2Hash(newPassword);
        if (!replaceCredentials(user, newHash, verifiedVersion + 1)) {
            User latest = getById(user.getId());
            ThrowUtils.throwIf(latest == null || latest.getCredentialVersion() != verifiedVersion,
                    ErrorCode.NOT_LOGIN_ERROR);
            // 同版本的哈希可能刚刚被登录升级。用升级后的哈希验证并重试。
            requirePassword(latest, currentPassword, "当前密码错误");
            ThrowUtils.throwIf(!replaceCredentials(latest, newHash, verifiedVersion + 1),
                    ErrorCode.OPERATION_ERROR, "密码状态已变化，请重试");
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(USER_LOGIN_STATE);
        }
        return true;
    }

    private boolean replaceCredentials(User user, String newHash, long newVersion) {
        return mapper.replaceCredentials(user.getId(), user.getUserPassword(), user.getCredentialVersion(),
                newHash, newVersion) == 1;
    }

    private void requirePassword(User user, String rawPassword, String message) {
        ThrowUtils.throwIf(user == null || !PasswordHashes.matches(rawPassword, user.getUserPassword()),
                ErrorCode.PARAMS_ERROR, message);
    }

    @Override
    public LoginUserVO getLoginUserVO(User user) {
        if (user == null) {
            return null;
        }
        LoginUserVO loginUserVO = new LoginUserVO();
        BeanUtil.copyProperties(user, loginUserVO);
        return loginUserVO;
    }

    @Override
    public long userRegister(String userAccount, String userPassword, String checkPassword) {
        // 1. 校验
        if (StrUtil.hasBlank(userAccount, userPassword, checkPassword)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参数为空");
        }
        if (userAccount.length() < 4) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "用户账号过短");
        }
        validateNewPassword(userPassword, checkPassword);
        // 2. 检查是否重复
        QueryWrapper queryWrapper = QueryWrapper.create()
                .where(equalIgnoringCaseAndTrailingSpaces("userAccount", userAccount));
        long count = this.mapper.selectCountByQuery(queryWrapper);
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "账号重复");
        }
        // 3. 加密
        String encryptPassword = argon2WritesEnabled
                ? PasswordHashes.argon2Hash(userPassword) : PasswordHashes.legacyHash(userPassword);
        // 4. 插入数据
        User user = new User();
        user.setUserAccount(userAccount);
        user.setUserPassword(encryptPassword);
        user.setUserName("无名");
        user.setUserRole(UserRoleEnum.USER.getValue());
        boolean saveResult;
        try {
            saveResult = this.save(user);
        } catch (DuplicateKeyException e) {
            // 两个并发注册都通过查重时，由唯一索引拒绝后写入的账号。
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "账号重复");
        }
        if (!saveResult) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "注册失败，数据库错误");
        }
        return user.getId();
    }

    private void validateNewPassword(String newPassword, String confirmPassword) {
        if (StrUtil.hasBlank(newPassword, confirmPassword)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参数为空");
        }
        if (newPassword.length() < 8 || confirmPassword.length() < 8) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "用户密码过短");
        }
        if (!newPassword.equals(confirmPassword)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "两次输入的密码不一致");
        }
    }
}
