package top.egon.cola.component.yaoguang.admin.bootstrap;

import jakarta.validation.Validator;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;

/**
 * 中文说明：摇光知识库与 Wiki 的独立管理宿主，统一使用受守卫 MyBatis-Plus 和本地事务。
 * English summary: Independent knowledge and Wiki host using guarded MyBatis-Plus and local transactions.
 */
@SpringBootApplication(scanBasePackages = {
        "top.egon.cola.component.yaoguang.admin",
        "top.egon.cola.component.yaoguang.workspace"
})
@EnableConfigurationProperties(EgonColaMybatisPlusProperties.class)
@MapperScan(basePackages = {
        "top.egon.cola.component.yaoguang.admin.knowledge.dao",
        "top.egon.cola.component.yaoguang.admin.wiki.dao",
        "top.egon.cola.component.yaoguang.admin.shared.dao",
        "top.egon.cola.component.yaoguang.admin.observability.dao",
        "top.egon.cola.component.yaoguang.admin.file.dao"
})
public class YaoguangAdminApplication {

    @Bean("yaoguangPrimaryValidationUtils")
    @Primary
    ValidationUtils yaoguangPrimaryValidationUtils(Validator validator) {
        return new ValidationUtils(validator);
    }

    public static void main(String[] args) {
        if (args.length > 0 && "migrate-only".equals(args[0])) {
            top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceMigrationCli.run(args);
            return;
        }
        SpringApplication.run(YaoguangAdminApplication.class, args);
    }
}
