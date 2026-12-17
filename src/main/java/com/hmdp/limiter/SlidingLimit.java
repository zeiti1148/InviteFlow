package com.hmdp.limiter;

import java.lang.annotation.*;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface SlidingLimit {
    String policy();
    int resourceParameter() default -1;
}
