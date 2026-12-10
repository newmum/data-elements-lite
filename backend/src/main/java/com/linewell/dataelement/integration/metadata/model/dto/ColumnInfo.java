package com.linewell.dataelement.integration.metadata.model.dto;

import lombok.Data;

/**
 * 字段信息
 * 
 * @author MetaUtil
 */
@Data
public class ColumnInfo {

    /** 实时元数据的实际读取方式；未知属性不能被当作 false 或空定义。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String metadataMethod;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> metadataUnknown;
    /** 每张表仅第一列携带诊断，避免宽表重复放大响应。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> metadataWarnings;

    /** Optional origin dialect, used when cross-database types have different semantics (Oracle DATE). */
    private String sourceDatabaseType;

    /**
     * 字段名
     */
    private String columnName;

    /** Preserve quoted names independently of the plain registered column name. */
    private Boolean quotedIdentifier;

    /**
     * 字段中文名/注释
     */
    private String columnComment;

    /**
     * 数据类型
     */
    private String dataType;

    /**
     * 完整类型（包含长度精度等）
     */
    private String columnType;

    /**
     * 字段长度
     */
    private Long length;

    /** Native length unit: CHAR, BYTE or UTF16; absent in legacy registration snapshots. */
    private String lengthSemantics;

    /** Native character and byte capacities, when the driver exposes them. */
    private Long characterLength;
    private Long byteLength;

    /** Server-side guard against rendering an already prepared target type twice. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String ddlTargetDatabaseType;

    /**
     * 数值精度
     */
    private Integer precision;

    /**
     * 小数位数
     */
    private Integer scale;

    /**
     * 是否可为空
     */
    private Boolean nullable;

    /**
     * 默认值
     */
    private String defaultValue;

    /**
     * 是否为主键
     */
    private Boolean primaryKey;

    /**
     * 是否自增
     */
    private Boolean autoIncrement;

    /**
     * 是否唯一
     */
    private Boolean unique;

    /**
     * 是否有索引
     */
    private Boolean indexed;

    /**
     * 字段序号
     */
    private Integer ordinalPosition;

    /**
     * 字符集
     */
    private String charset;

    /**
     * 排序规则
     */
    private String collation;

    /**
     * 额外信息
     */
    private String extra;
}
