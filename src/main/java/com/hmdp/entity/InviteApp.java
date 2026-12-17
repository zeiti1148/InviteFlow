package com.hmdp.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@Data
@TableName("invite_app")
public class InviteApp {
    private Long id;
    private Long ownerId;
    private String name;
}
