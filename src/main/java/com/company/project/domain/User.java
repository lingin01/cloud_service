package com.company.project.domain;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/** 账号持久化实体。时间由 MyBatis 按UTC填充，删除采用逻辑标记。 */
@Data
@TableName("user_account")
public class User {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String username;
    // 数据库存储密码摘要，账号查询接口返回前会移除该字段。
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @TableField("password_hash")
    private String password;
    @TableField("display_name")
    private String realName;
    @TableField(exist = false)
    private String phone;
    @TableField(exist = false)
    private String email;
    @TableField(exist = false)
    private String avatar;
    @TableField("enabled")
    private Integer status;
    @TableField("role")
    private String roleCode;
    @TableField(value = "created_at", fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    private LocalDateTime lastLoginAt;
    @TableField(value = "updated_at", fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String profileJson;
    public String getPhone(){return phone==null?profile("phone"):phone;}
    public String getEmail(){return email==null?profile("email"):email;}
    public String getAvatar(){return avatar==null?profile("avatar"):avatar;}
    public void setPhone(String value){phone=value;profile("phone",value);}
    public void setEmail(String value){email=value;profile("email",value);}
    public void setAvatar(String value){avatar=value;profile("avatar",value);}
    private void profile(String key,String value){try{var mapper=new com.fasterxml.jackson.databind.ObjectMapper();var node=profileJson==null?mapper.createObjectNode():(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(profileJson);node.put(key,value);profileJson=mapper.writeValueAsString(node);}catch(Exception e){throw new IllegalStateException("账号资料无法保存",e);}}
    private String profile(String key){try{if(profileJson==null)return null;var n=new com.fasterxml.jackson.databind.ObjectMapper().readTree(profileJson).get(key);return n==null||n.isNull()?null:n.asText();}catch(Exception e){return null;}}
    @TableLogic
    private Integer deleted;
}
