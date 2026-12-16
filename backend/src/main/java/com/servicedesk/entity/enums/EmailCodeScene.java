package com.servicedesk.entity.enums;

import java.util.Locale;

import com.servicedesk.common.exception.BusinessException;

/**
 * 邮箱验证码使用场景枚举，对应接口文档「枚举」一节的取值。
 *
 * <p>
 * 属于领域枚举层。场景在签发时写入缓存键，校验时按场景取码：
 * 用注册场景的码登录、或用登录场景的码注册，都会因为取不到对应键而按验证码无效处理。
 * </p>
 */
public enum EmailCodeScene {

    /** 注册场景：只用于邮箱注册，签发前先校验邮箱未被占用。 */
    REGISTER,

    /** 登录场景：只用于邮箱验证码登录，未注册或停用账号也返回成功但不投递。 */
    LOGIN;

    /**
     * 解析场景字符串，忽略大小写与首尾空白。
     *
     * @param rawScene 原始场景值
     * @return 场景枚举
     * @throws BusinessException 取值为空或非法时抛 400，提示不包含任何内部信息
     */
    public static EmailCodeScene from(String rawScene) {
        if (rawScene == null || rawScene.isBlank()) {
            throw new BusinessException(400, "验证码场景非法");
        }
        try {
            return valueOf(rawScene.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "验证码场景非法");
        }
    }
}
