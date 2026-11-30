package top.egon.cola.component.yaoguang.admin.file.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration(value = "portalAvatarConfiguration", proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "yaoguang.portal-avatar", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PortalAvatarProperties.class)
public class PortalAvatarConfiguration {

    @Bean(name = "portalAvatarS3Client", destroyMethod = "close")
    S3Client portalAvatarS3Client(@Qualifier(PortalAvatarProperties.BEAN_NAME) PortalAvatarProperties properties) {
        return S3Client.builder()
                .endpointOverride(properties.s3Endpoint())
                .region(Region.of(properties.s3Region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.s3AccessKeyId(), properties.s3SecretAccessKey())))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(3))
                        .socketTimeout(Duration.ofSeconds(8)))
                .overrideConfiguration(builder -> builder.apiCallTimeout(Duration.ofSeconds(12)))
                .build();
    }
}
