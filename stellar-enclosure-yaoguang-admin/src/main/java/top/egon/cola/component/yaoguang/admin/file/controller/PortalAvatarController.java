package top.egon.cola.component.yaoguang.admin.file.controller;

import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.PATH;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.converter.PortalAvatarReceiptConverter;
import top.egon.cola.component.yaoguang.admin.file.domain.vo.PortalAvatarReceiptVO;
import top.egon.cola.component.yaoguang.admin.file.service.PortalAvatarService;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;

@Slf4j
@Validated
@RestController("portalAvatarController")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@RequestMapping(PATH)
@ConditionalOnProperty(prefix = "yaoguang.portal-avatar", name = "enabled", havingValue = "true")
public class PortalAvatarController {
    @Qualifier("portalAvatarService")
    private final PortalAvatarService service;

    @Qualifier("portalAvatarReceiptConverterImpl")
    private final PortalAvatarReceiptConverter converter;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @PermissionResource(key = "yaoguang.api.portalAvatar.upload", type = ResourceType.API,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "api.portalAvatar.upload",
            oauthScopes = "portal:entry")
    public ResponseEntity<PortalAvatarReceiptVO> upload(@AuthenticationPrincipal @NotNull IdentityPrincipal identity,
            @RequestPart("file") @NotNull MultipartFile file) {
        var receipt = converter.toTarget(service.upload(identity, file));
        return ResponseEntity.created(URI.create(receipt.getUrl())).cacheControl(CacheControl.noStore()).body(receipt);
    }

    @GetMapping("/{fileId}")
    @PermissionResource(key = "yaoguang.api.portalAvatar.download", type = ResourceType.API,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "api.portalAvatar.download",
            oauthScopes = "portal:entry")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal @NotNull IdentityPrincipal identity,
            @PathVariable("fileId") @Pattern(regexp = PortalAvatarProperties.FILE_ID_PATTERN) String fileId) {
        var content = service.download(identity, fileId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(content.getContentType()))
                .header("X-Content-Type-Options", "nosniff")
                .body(content.getBytes());
    }
}
