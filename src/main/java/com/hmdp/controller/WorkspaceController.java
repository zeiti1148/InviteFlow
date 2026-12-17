package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.limiter.SlidingLimit;
import com.hmdp.service.WorkspaceQuery;
import com.hmdp.utils.UserHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class WorkspaceController {
    private final WorkspaceQuery query;

    public WorkspaceController(WorkspaceQuery query) {
        this.query = query;
    }

    @SlidingLimit(policy = "display")
    @GetMapping("/catalog")
    public Result catalog(@RequestParam(defaultValue = "1") int page,
                          @RequestParam(defaultValue = "") String search,
                          @RequestParam(required = false) Long batchId) {
        return query.catalog(UserHolder.getUser().getId(), page, search, batchId);
    }

    @GetMapping("/me/claims")
    public Result claims(@RequestParam(defaultValue = "1") int page) {
        return query.claims(UserHolder.getUser().getId(), page);
    }
}
