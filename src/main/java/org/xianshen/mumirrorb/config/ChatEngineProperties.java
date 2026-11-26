package org.xianshen.mumirrorb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;


/** Chat command authorization settings. */
@Data
@Component
@ConfigurationProperties(prefix = "chat")
public class ChatEngineProperties {

    private boolean createRecordEnabled = false;
}
