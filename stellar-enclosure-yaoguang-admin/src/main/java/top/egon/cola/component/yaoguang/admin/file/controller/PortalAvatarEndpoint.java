package top.egon.cola.component.yaoguang.admin.file.controller;

import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.PATH;
import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.FILE_ID_PATTERN;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.converter.PortalAvatarReceiptConverter;
import top.egon.cola.component.yaoguang.admin.file.service.PortalAvatarService;
import top.egon.cola.component.yaoguang.admin.shared.domain.vo.GatewayAdminErrorVO;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressRequestContextVO;

/** Invoked after the dedicated Portal bearer chain authorizes the exact avatar route. */
@Slf4j
@RequiredArgsConstructor
public final class PortalAvatarEndpoint extends OncePerRequestFilter {
    private final StandardServletMultipartResolver multipart = new StandardServletMultipartResolver();

    @Qualifier("portalAvatarService")
    private final PortalAvatarService service;
    @Qualifier("portalAvatarReceiptConverterImpl")
    private final PortalAvatarReceiptConverter converter;
    @Qualifier("gatewayPersistenceContextComponent")
    private final GatewayPersistenceContextComponent persistence;
    @Qualifier(PortalAvatarProperties.BEAN_NAME)
    private final PortalAvatarProperties properties;
    @Qualifier("jacksonObjectMapper")
    private final ObjectMapper mapper;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var identity = (IdentityPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        var ingress = TenantIngressRequestContextVO.find(request);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        try {
            // Native endpoints run before the outer persistence filter, so enter its normal tenant context here.
            Callable<Void> work = () -> {
                if (HttpMethod.POST.matches(request.getMethod())) {
                    upload(request, response, identity, publicAvatarDirectory(ingress));
                } else {
                    download(request, response, identity);
                }
                return null;
            };
            if (ingress.isPresent()) {
                persistence.callForPortalAvatar(ingress.get(), identity.tenantId(), work);
            } else {
                persistence.call(identity.tenantId(), work);
            }
        } catch (CommonException failure) {
            error(response, failure.getCode(), failure.getStatus(), failure.getMessage());
        } catch (MaxUploadSizeExceededException failure) {
            error(response, 413, "PORTAL_AVATAR_TOO_LARGE", "头像文件不能超过 2 MB");
        } catch (MultipartException | IllegalArgumentException failure) {
            error(response, 400, "PORTAL_AVATAR_INVALID_REQUEST", "头像上传请求无效");
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            if (response.isCommitted()) {
                throw new ServletException("PORTAL_AVATAR_REQUEST_FAILED", failure);
            }
            log.error("Portal avatar request failed: method={}, cause={}",
                    request.getMethod(), failure.getClass().getSimpleName());
            error(response, 500, "PORTAL_AVATAR_REQUEST_FAILED", "头像请求失败");
        }
    }

    private URI publicAvatarDirectory(Optional<TenantIngressRequestContextVO> ingress) {
        return ingress.map(context -> URI.create("https://" + context.snapshot().host() + PortalAvatarProperties.INGRESS_PATH + "/"))
                .orElseGet(properties::legacyAvatarDirectory);
    }

    private void upload(HttpServletRequest request, HttpServletResponse response, IdentityPrincipal identity,
            URI publicAvatarDirectory) throws IOException {
        String type = request.getContentType();
        if (type == null || !MediaType.MULTIPART_FORM_DATA.isCompatibleWith(MediaType.parseMediaType(type))) {
            error(response, 415, "PORTAL_AVATAR_MEDIA_TYPE_UNSUPPORTED", "请使用 multipart/form-data 上传头像");
            return;
        }
        var parts = multipart.resolveMultipart(request);
        try {
            var file = parts.getFile("file");
            if (file == null) {
                error(response, 422, "PORTAL_AVATAR_FILE_REQUIRED", "请选择头像文件");
                return;
            }
            var receipt = converter.toTarget(service.upload(identity, file, publicAvatarDirectory));
            response.setStatus(HttpServletResponse.SC_CREATED);
            response.setHeader(HttpHeaders.LOCATION, receipt.getUrl());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            mapper.writeValue(response.getOutputStream(), receipt);
        } finally {
            multipart.cleanupMultipart(parts);
        }
    }

    private void download(HttpServletRequest request, HttpServletResponse response, IdentityPrincipal identity) throws IOException {
        String fileId = request.getRequestURI().substring(request.getContextPath().length() + PATH.length() + 1);
        if (!fileId.matches(FILE_ID_PATTERN)) {
            error(response, 400, "PORTAL_AVATAR_FILE_ID_INVALID", "头像文件标识无效");
            return;
        }
        var content = service.download(identity, fileId);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(content.getContentType());
        response.setContentLength(content.getBytes().length);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.getOutputStream().write(content.getBytes());
    }

    private void error(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), new GatewayAdminErrorVO(code, message, null, List.of(), Instant.now()));
    }
}
