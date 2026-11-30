package top.egon.cola.component.yaoguang.admin.file.domain.bo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.Accessors;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Accessors(chain = true)
public class PortalAvatarContentBO {
    private String contentType;
    @ToString.Exclude
    private byte[] bytes;
}
