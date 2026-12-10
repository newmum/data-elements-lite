package com.linewell.dataelement.integration.metadata.ddl;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import java.io.Reader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTimeoutException;
import java.util.*;

/** Bounded, read-only native definition lookup for one already-authorized source object. */
final class NativeSourceDefinition {
    private NativeSourceDefinition() {}
    record Facts(String status,String message,SQLCreateTableStatement table) {}
    static Facts read(Connection connection,DatabaseType type,String owner,String table) {
        return read(connection,type,owner,table,new Budget());
    }
    // 同一次目录/原生DDL探查共用截止时间，不能为每条SQL重新获得15秒。
    static final class Budget {
        private final long deadline;
        private final java.util.function.LongSupplier clock;
        Budget() { this(java.time.Duration.ofSeconds(8)); }
        Budget(java.time.Duration timeout) { this(timeout,System::nanoTime); }
        Budget(java.time.Duration timeout,java.util.function.LongSupplier clock) { this.clock=clock;deadline=clock.getAsLong()+timeout.toNanos(); }
        int seconds() throws SQLTimeoutException {
            long remaining=deadline-clock.getAsLong();
            if(remaining<=0)throw new SQLTimeoutException("Source metadata read deadline exceeded");
            return (int)Math.max(1,(remaining+999_999_999L)/1_000_000_000L);
        }
    }
    static Facts read(Connection connection,DatabaseType type,String owner,String table,Budget budget) {
        if((type!=DatabaseType.ORACLE))
            return new Facts("unsupported","当前来源使用系统目录识别",null);
        try {
            budget.seconds();
            return readDefinition(connection,type,owner,table,budget);
        } catch(SQLTimeoutException timeout) {
            return new Facts("timeout","来源原生DDL读取超时；分区和约束继续按系统目录识别",null);
        }
    }
    private static Facts readDefinition(Connection connection,DatabaseType type,String owner,String table,Budget budget) {
        try(var statement=connection.prepareStatement("SELECT DBMS_METADATA.GET_DDL('TABLE', ?, ?) AS TABLE_DDL FROM DUAL")) {
            statement.setQueryTimeout(budget.seconds());statement.setMaxRows(1);statement.setString(1,table);statement.setString(2,owner);
            try(var result=statement.executeQuery()) {
                if(!result.next())return new Facts("unavailable","未取得来源DDL，继续按系统目录识别",null);
                String ddl;
                try(Reader reader=characterStream(result)) {
                    if(reader==null)ddl=result.getString(1);
                    else {
                        StringBuilder text=new StringBuilder();char[] chunk=new char[8192];int size;
                        while((size=reader.read(chunk))!=-1) {
                            budget.seconds();
                            if(text.length()+size>2*1024*1024)return new Facts("too_large","来源DDL超过2MiB，未截断解析，继续按系统目录识别",null);
                            text.append(chunk,0,size);
                        }
                        ddl=text.toString();
                    }
                }
                if(ddl==null||ddl.isBlank())return new Facts("unavailable","来源DDL为空，继续按系统目录识别",null);
                if(ddl.length()>2*1024*1024)return new Facts("too_large","来源DDL超过2MiB，未截断解析，继续按系统目录识别",null);
                try {
                    var statements=PortableSqlParser.parse(ddl,type);
                    if(!statements.isEmpty()&&statements.getFirst() instanceof SQLCreateTableStatement create)
                        return new Facts("available","已读取来源原生DDL并与系统目录交叉识别",create);
                } catch(RuntimeException vendorSyntax) {
                    return new Facts("read_unparsed","已取得来源DDL；部分原生语法未自动解析，继续按系统目录识别",null);
                }
                return new Facts("read_unparsed","已取得来源DDL，未识别为普通表定义，继续按系统目录识别",null);
            }
        } catch(SQLTimeoutException timeout) {
            return new Facts("timeout","来源原生DDL读取超时；分区和约束继续按系统目录识别",null);
        } catch(SQLException failure) {
            int code=Math.abs(failure.getErrorCode());
            if(code==1031||code==31603)
                return new Facts("permission_denied","原生DDL接口未返回该对象定义（数据库错误码"+code+"）；表查询权限与DDL提取权限不同，分区和约束继续按系统目录识别",null);
            if(failure instanceof SQLFeatureNotSupportedException||"0A000".equals(failure.getSQLState())
                    ||Set.of(904,6550,6553,6576).contains(code))
                return new Facts("unsupported","当前来源未提供兼容的DBMS_METADATA接口；分区和约束按系统目录识别",null);
            return new Facts("unavailable","原生DDL接口调用失败（数据库错误码"+code+"）；分区和约束继续按系统目录识别",null);
        } catch(Exception unavailable) {
            return new Facts("unavailable","原生DDL内容读取失败；分区和约束继续按系统目录识别",null);
        }
    }

    private static Reader characterStream(ResultSet result) throws SQLException {
        // Oracle-compatible drivers may only expose text/CLOB through getString.
        // Reuse the same result; this fallback must not issue another query.
        try { return result.getCharacterStream(1); }
        catch(SQLFeatureNotSupportedException | UnsupportedOperationException unsupported) { return null; }
        catch(SQLException failure) {
            if("0A000".equals(failure.getSQLState())||Math.abs(failure.getErrorCode())==17023)return null;
            throw failure;
        }
    }

    static List<Map<String,Object>> constraints(SQLCreateTableStatement table) {
        List<Map<String,Object>> facts=new ArrayList<>();
        if(table==null)return facts;
        for(var element:table.getTableElementList())if(element instanceof SQLUniqueConstraint key) {
            facts.add(Map.of("name",key.getName()==null?"":SQLUtils.normalize(key.getName().toString()),
                    "type",key instanceof SQLPrimaryKey?"P":"U","columns",key.getColumns().stream()
                            .map(c->SQLUtils.normalize(c.getExpr().toString())).toList()));
        }
        for(var column:table.getColumnDefinitions())for(var key:column.getConstraints()) {
            if(key instanceof SQLColumnPrimaryKey||key instanceof SQLColumnUniqueKey)
                facts.add(Map.of("name",key.getName()==null?"":SQLUtils.normalize(key.getName().toString()),
                        "type",key instanceof SQLColumnPrimaryKey?"P":"U","columns",List.of(SQLUtils.normalize(column.getColumnName()))));
        }
        return facts;
    }

    static Map<String,Object> partitions(SQLCreateTableStatement table) {
        if(table==null||table.getPartitioning()==null)return null;
        var partitioning=table.getPartitioning();
        if(partitioning.getSubPartitionBy()!=null||partitioning.getColumns().size()!=1
                ||!(partitioning instanceof SQLPartitionByRange||partitioning instanceof SQLPartitionByList))return null;
        String field=SQLUtils.normalize(partitioning.getColumns().getFirst().toString());
        var column=table.getColumnDefinitions().stream().filter(c->SQLUtils.normalize(c.getColumnName()).equalsIgnoreCase(field)).findFirst();
        if(column.isEmpty())return null;
        boolean range=partitioning instanceof SQLPartitionByRange;
        String interval=range&&((SQLPartitionByRange)partitioning).getInterval()!=null?((SQLPartitionByRange)partitioning).getInterval().toString():"";
        List<Map<String,Object>> rows=new ArrayList<>();
        for(var partition:partitioning.getPartitions()) {
            if(rows.size()==TablePartitions.MAX_PARTITIONS)return null;
            if(partition.getValues()==null||partition.getValues().getItems().isEmpty())return null;
            String values=partition.getValues().getItems().stream().map(Object::toString).collect(java.util.stream.Collectors.joining(","));
            rows.add(Map.of("PARTITION_NAME",SQLUtils.normalize(partition.getName().toString()),"HIGH_VALUE",values));
        }
        return PartitionMetadataReader.analyze(range?"RANGE":"LIST","NONE",field,column.get().getDataType().getName(),rows,interval);
    }
}
