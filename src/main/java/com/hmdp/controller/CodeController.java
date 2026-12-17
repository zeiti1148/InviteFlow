package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.service.CodeLifecycleService;
import com.hmdp.utils.*;

import org.springframework.web.bind.annotation.*;

import java.util.Map;

import javax.annotation.Resource;

@RestController
@RequestMapping("/api")
public class CodeController {
    @Resource
    private CodeLifecycleService codes;
    @Resource
    private CodeCipher cipher;

    private long user() {
        return UserHolder.getUser().getId();
    }

    @PostMapping("/codes/activate")
    public Result activate(@RequestBody Map<String, String> r) {
        if (r.get("appId") == null
                || !r.get("appId").matches("[0-9]{1,18}")
                || r.get("code") == null
                || !r.get("code").matches("[A-Za-z0-9_-]{32}"))
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "邀请码或应用参数无效");
        return Result.ok(
                codes.activate(
                        Long.parseLong(r.get("appId")), user(), cipher.digest(r.get("code"))));
    }

    @GetMapping("/me/qualifications")
    public Result qualifications() {
        return Result.ok(codes.qualifications(user()));
    }

    @GetMapping("/management/pending")
    public Result pending() {
        return Result.ok(codes.pending(user()));
    }

    @PostMapping("/claims/{id}/retry")
    public Result retry(@PathVariable long id) {
        codes.manage(id, user(), false);
        return Result.ok();
    }

    @PostMapping("/claims/{id}/terminate")
    public Result terminate(@PathVariable long id) {
        codes.manage(id, user(), true);
        return Result.ok();
    }

    @PostMapping("/claims/{id}/expiry-check")
    public Result expire(@PathVariable long id) {
        return Result.ok(codes.expireOwned(id, user()));
    }
}
