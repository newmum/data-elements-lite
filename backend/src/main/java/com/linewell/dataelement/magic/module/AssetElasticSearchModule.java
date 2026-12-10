package com.linewell.dataelement.magic.module;

import com.linewell.dataelement.integration.search.EsCommonService;

import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.magicapi.elasticsearch.ElasticSearchIndex;
import org.ssssssss.magicapi.elasticsearch.ElasticSearchModule;
import org.ssssssss.script.annotation.Comment;

/** Original Magic Elasticsearch facade using the dedicated Lite index namespace. */
@Component
@MagicModule("assetEs")
public class AssetElasticSearchModule {

    private final ElasticSearchModule delegate;
    private final EsCommonService esCommonService;

    public AssetElasticSearchModule(
            ElasticSearchModule delegate,
            EsCommonService esCommonService
    ) {
        this.delegate = delegate;
        this.esCommonService = esCommonService;
    }

    @Comment("获取 Lite 独立命名空间内的 Elasticsearch 索引")
    public ElasticSearchIndex index(String indexName) {
        return delegate.index(esCommonService.ensureIndexReady(indexName));
    }
}
