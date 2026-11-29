package com.zdan.paimengaicodemother.controller;

import com.zdan.paimengaicodemother.common.BaseResponse;
import com.zdan.paimengaicodemother.common.ResultUtils;
import com.zdan.paimengaicodemother.cutover.CutoverWrite;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.ratelimiter.annotaion.RateLimit;
import com.zdan.paimengaicodemother.ratelimiter.enums.RateLimitType;
import com.zdan.paimengaicodemother.service.ChatImageService;
import com.zdan.paimengaicodemother.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/app/chat/images")
public class ChatImageController {
    private final ChatImageService images;
    private final UserService users;

    public ChatImageController(ChatImageService images, UserService users) {
        this.images = images;
        this.users = users;
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @CutoverWrite
    @RateLimit(key = "chat-image-upload", rate = 20, rateInterval = 60, limitType = RateLimitType.USER)
    public BaseResponse<ChatImageVO> upload(@RequestParam("file") MultipartFile file, HttpServletRequest request) {
        return ResultUtils.success(images.upload(users.getLoginUser(request).getId(), file));
    }

    @GetMapping("/{id}/content")
    public void content(@PathVariable long id, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        String fetchMode = request.getHeader("Sec-Fetch-Mode");
        if ("no-cors".equalsIgnoreCase(fetchMode)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        try {
            var image = images.owned(users.getLoginUser(request).getId(), id);
            try (var stream = images.open(image)) {
                response.setContentType(image.mimeType());
                response.setContentLengthLong(image.sizeBytes());
                response.setHeader("X-Content-Type-Options", "nosniff");
                stream.transferTo(response.getOutputStream());
            }
        } catch (BusinessException error) {
            int status = error.getCode() == ErrorCode.NOT_LOGIN_ERROR.getCode()
                    ? HttpServletResponse.SC_UNAUTHORIZED
                    : error.getCode() == ErrorCode.NO_AUTH_ERROR.getCode() ? HttpServletResponse.SC_NOT_FOUND
                    : HttpServletResponse.SC_SERVICE_UNAVAILABLE;
            response.sendError(status);
        } catch (IOException error) {
            if (response.isCommitted()) {
                throw new IOException("图片响应传输中断");
            }
            response.resetBuffer();
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
    }
}
