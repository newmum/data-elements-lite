package com.linewell.dataelement.integration.search.config;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "es")
public class EsProperties {
    /**
     * Lite 独立索引前缀；可在固定前缀后补充环境名。
     * 不接受空前缀或完整版索引前缀。
     */
    private String prefix="data_elements_lite_";
    private Init init = new Init();
    

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        if(prefix==null||!prefix.matches("data_elements_lite_[a-z0-9_]*"))
            throw new IllegalArgumentException("Lite索引前缀必须位于独立data_elements_lite_命名空间");
        this.prefix=prefix;
    }

    public Init getInit() {
        return init;
    }

    public void setInit(Init init) {
        this.init = init;
    }

    

    

    public static class Init {
        private boolean enabled = false;
        private List<String> indices = new ArrayList<>();
        private List<String> keywordStringIndices = new ArrayList<>(List.of("dataassets"));

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getIndices() {
            return indices;
        }

        public void setIndices(List<String> indices) {
            this.indices = indices;
        }

        /**
         * Projection indices whose dynamically discovered string fields must be
         * mapped as keyword so they remain sortable and aggregatable.
         */
        public List<String> getKeywordStringIndices() {
            return keywordStringIndices;
        }

        public void setKeywordStringIndices(List<String> keywordStringIndices) {
            this.keywordStringIndices = keywordStringIndices;
        }
    }

    
}


