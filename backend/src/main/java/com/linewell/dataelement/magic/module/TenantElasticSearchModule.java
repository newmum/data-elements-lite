package com.linewell.dataelement.magic.module;

import com.linewell.dataelement.integration.search.EsCommonService;

import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.magicapi.elasticsearch.ElasticSearchIndex;
import org.ssssssss.magicapi.elasticsearch.ElasticSearchModule;
import org.ssssssss.script.annotation.Comment;

/**
 * Compatibility facade for the original Magic API Elasticsearch plugin.
 *
 * <p>Magic scripts keep the plugin's familiar
 * {@code tenantEs.index(name).search(...)} API while physical index selection
 * is fixed to the Lite index namespace; no tenant lookup or routing is performed.</p>
 */
@Component
@MagicModule("tenantEs")
public class TenantElasticSearchModule {

    private final ElasticSearchModule delegate;
    private final EsCommonService esCommonService;

    public TenantElasticSearchModule(
            ElasticSearchModule delegate,
            EsCommonService esCommonService
    ) {
        this.delegate = delegate;
        this.esCommonService = esCommonService;
    }

    @Comment("获取 Lite 工作区的 Elasticsearch 索引")
    public ElasticSearchIndex index(String indexName) {
        return delegate.index(esCommonService.ensureIndexReady(indexName));
    }
}
