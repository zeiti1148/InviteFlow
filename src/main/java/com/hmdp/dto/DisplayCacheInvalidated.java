package com.hmdp.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class DisplayCacheInvalidated {
    public static final String TYPE = "DISPLAY_CACHE_INVALIDATE";

    private int schemaVersion;
    private String eventId;
    private List<Resource> resources;

    public enum Kind {
        APP, BATCH
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Resource {
        private Kind kind;
        private long id;
    }
}
