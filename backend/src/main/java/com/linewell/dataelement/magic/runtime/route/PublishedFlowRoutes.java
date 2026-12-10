package com.linewell.dataelement.magic.runtime.route;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.service.MagicResourceService;

/** Resolves the published flow namespace from the current Magic group. */
@Component
public class PublishedFlowRoutes {
    public static final String GROUP_ID = "e5ce028f1797312d57c628b66ffcf657";

    private final MagicResourceService resources;
    private final String configuredPublicPrefix;

    public PublishedFlowRoutes(@Lazy MagicResourceService resources,
                               @Value("${flowserve.runtime.public-prefix}") String legacyPublicPrefix) {
        this.resources = resources;
        this.configuredPublicPrefix = legacyPublicPrefix;
    }

    public Layout layout() {
        var group = resources.getGroup(GROUP_ID);
        if (group == null) {
            throw new IllegalStateException("缺少 Magic 服务编排发布分组");
        }
        String path = resources.getGroupPath(GROUP_ID);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("Magic 发布分组路径为空");
        }
        String groupPath = ("/" + path).replaceAll("/+", "/").replaceAll("/$", "");
        Object configured = group.getAttribute("flowservePublishedSegment");
        String segment = configured == null
                ? configuredPublicPrefix.substring(configuredPublicPrefix.lastIndexOf('/') + 1)
                : configured.toString();
        if (!segment.matches("[a-z][a-z0-9]*")) {
            throw new IllegalStateException("Magic 发布分组的服务路径段无效");
        }
        return new Layout(groupPath, "/" + segment);
    }

    public Match match(ApiInfo api) {
        if (api == null || !GROUP_ID.equals(api.getGroupId())) {
            return null;
        }
        var layout = layout();
        if (!layout.contains(api.getPath())) {
            return null;
        }
        return new Match(api.getId(), layout.groupPath() + api.getPath());
    }

    public record Layout(String groupPath, String relativePrefix) {
        public String apiPath(String path) {
            return relativePrefix + path;
        }

        public String publicPath(String path) {
            return groupPath + apiPath(path);
        }

        public boolean contains(String path) {
            return path != null && path.startsWith(relativePrefix + "/") && path.length() > relativePrefix.length() + 1;
        }
    }

    public record Match(String resourceId, String path) {
    }
}
