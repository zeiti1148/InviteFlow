package com.hmdp.controller;

import com.hmdp.dto.BatchRequest;
import com.hmdp.dto.ClaimView;
import com.hmdp.dto.DisplayCacheInvalidated;
import com.hmdp.dto.DisplayCacheInvalidated.Kind;
import com.hmdp.dto.Result;
import com.hmdp.limiter.SlidingLimit;
import com.hmdp.service.CodeLifecycleService;
import com.hmdp.service.InviteDisplayCache;
import com.hmdp.service.InviteService;
import com.hmdp.utils.UserHolder;
import java.util.Map;
import javax.annotation.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class InviteController {

    @Resource
    private CodeLifecycleService codes;

    @Resource
    private InviteService service;

    @Resource
    private InviteDisplayCache display;

    @PostMapping("/apps")
    public Result app(@RequestBody Map<String, String> request) {
        return Result.ok(service.createApp(user(), request.get("name")));
    }

    @SlidingLimit(policy = "display")
    @GetMapping("/apps/{app}")
    public Result appDetail(@PathVariable long app) {
        DisplayCacheInvalidated.Resource resource = new DisplayCacheInvalidated.Resource(Kind.APP, app);
        return Result.ok(display.detail(resource));
    }

    @SlidingLimit(policy = "display")
    @GetMapping("/batches/{batch}")
    public Result batchDetail(@PathVariable long batch) {
        DisplayCacheInvalidated.Resource resource = new DisplayCacheInvalidated.Resource(Kind.BATCH, batch);
        return Result.ok(display.detail(resource));
    }

    @GetMapping("/apps/mine")
    public Result apps() {
        return Result.ok(service.apps(user()));
    }

    @PostMapping("/apps/{app}/batches")
    public Result batch(@PathVariable long app, @RequestBody BatchRequest request) {
        return Result.ok(service.createBatch(app, user(), request));
    }

    @GetMapping("/apps/{app}/batches")
    public Result batches(@PathVariable long app) {
        return Result.ok(service.batches(app, user()));
    }

    @PostMapping("/apps/{app}/batches/{batch}/publish")
    public Result publish(@PathVariable long app, @PathVariable long batch) {
        return Result.ok(service.publish(app, batch, user()));
    }

    @SlidingLimit(policy = "claim", resourceParameter = 0)
    @PostMapping("/batches/{batch}/claims")
    public ResponseEntity<Result> claim(@PathVariable long batch) {
        long userId = user();
        ClaimView accepted = service.accept(batch, userId);
        return ResponseEntity.accepted().body(Result.ok(accepted));
    }

    @GetMapping("/claims/{id}")
    public Result result(@PathVariable long id) {
        return Result.ok(codes.result(id, user()));
    }

    private long user() {
        return UserHolder.getUser().getId();
    }
}
