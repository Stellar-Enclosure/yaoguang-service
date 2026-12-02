package top.egon.cola.component.yaoguang.admin.file.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Instant;
import java.util.Set;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.domain.po.PortalAvatarPO;
import top.egon.cola.component.yaoguang.admin.file.repository.PortalAvatarRepository;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;

class PortalAvatarServiceTest {
    private final S3Client s3 = mock(S3Client.class);
    private final PortalAvatarRepository repository = mock(PortalAvatarRepository.class);
    private final PortalAvatarProperties properties = new PortalAvatarProperties(true,
            URI.create("https://portal.example/api"), URI.create("https://identity.example/tenants/11"), "11",
            URI.create("https://s3.example"), "us-east-1", "private-files", "test-access", "test-secret");
    private final PortalAvatarService service = new PortalAvatarService(properties, repository, s3);

    @Test
    void makesTheOriginalImageAvailableOnlyThroughAnOwnerScopedMetadataLookup() throws Exception {
        byte[] image;
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(3000, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
            image = bytes.toByteArray();
        }

        doAnswer(invocation -> {
            var builder = PutObjectRequest.builder();
            invocation.<Consumer<PutObjectRequest.Builder>>getArgument(0).accept(builder);
            assertThat(builder.build()).satisfies(request -> {
                assertThat(request.bucket()).isEqualTo("private-files");
                assertThat(request.key()).startsWith("yaoguang/portal-avatar/11/");
                assertThat(request.contentType()).isEqualTo("image/png");
            });
            try (var payload = invocation.<RequestBody>getArgument(1).contentStreamProvider().newStream()) {
                assertThat(payload.readAllBytes()).isEqualTo(image);
            }
            return PutObjectResponse.builder().build();
        }).when(s3).putObject(Mockito.<Consumer<PutObjectRequest.Builder>>any(), any(RequestBody.class));
        when(repository.saveAvatar(any())).thenAnswer(invocation -> {
            PortalAvatarPO stored = invocation.getArgument(0);
            assertThat(stored.getOwnerSubject()).isEqualTo("owner");
            assertThat(stored.getIdentityTenantId()).isEqualTo(11L);
            when(repository.findOwned(11L, "owner", stored.getFileId())).thenReturn(stored);
            return true;
        });

        var uploaded = service.upload(identity("owner"), new MockMultipartFile("file", "C:\\temp\\头像.png",
                "application/octet-stream", image), properties.legacyAvatarDirectory());
        assertThat(uploaded.url()).isEqualTo("https://portal.example" + PortalAvatarProperties.PATH + "/" + uploaded.fileId());
        assertThat(uploaded.fileName()).isEqualTo("头像.png");
        assertThat(uploaded.size()).isEqualTo(image.length);
        when(s3.getObject(Mockito.<Consumer<GetObjectRequest.Builder>>any())).thenReturn(new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength((long) image.length).build(), new ByteArrayInputStream(image)));
        assertThat(service.download(identity("owner"), uploaded.fileId()).getBytes()).isEqualTo(image);
        assertThatThrownBy(() -> service.download(identity("other-owner"), uploaded.fileId()))
                .isInstanceOfSatisfying(CommonException.class, failure -> assertThat(failure.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> service.download(identity("owner", "12"), uploaded.fileId()))
                .isInstanceOfSatisfying(CommonException.class, failure -> assertThat(failure.getCode()).isEqualTo(404));
        verify(s3).getObject(Mockito.<Consumer<GetObjectRequest.Builder>>any());
    }

    @Test
    void rejectsANonImageDespiteItsFileNameAndDeclaredMediaTypeBeforeAnyWrite() {
        var fakeImage = new MockMultipartFile("file", "avatar.png", "image/png", new byte[] {1, 2, 3});

        assertThatThrownBy(() -> service.upload(identity("owner"), fakeImage, properties.legacyAvatarDirectory()))
                .isInstanceOfSatisfying(CommonException.class, failure -> assertThat(failure.getCode()).isEqualTo(422));
        verifyNoInteractions(s3, repository);
    }

    private static IdentityPrincipal identity(String subject) {
        return identity(subject, "11");
    }

    private static IdentityPrincipal identity(String subject, String tenantId) {
        var now = Instant.now();
        return new IdentityPrincipal(subject, tenantId, "1", Set.of("https://portal.example/api"), now, now.plusSeconds(600),
                new AuthenticationContext("PASSWORD", now));
    }
}
