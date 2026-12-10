package com.linewell.dataelement.integration.nifi.canvas.lifecycle;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Locale;
import javax.sql.DataSource;
import org.apache.commons.lang3.function.FailableSupplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class NifiMutationAspect {
    // The dedicated single pool uses the shared NiFi advisory lock across JVMs.
    private static final String LOCK_NAME = "data-elements:nifi:canvas-mutation:v1";
    private static final int DM_LOCK_ID = LOCK_NAME.hashCode() & 0x3fffffff;
    private static final long PG_LOCK_ID = LOCK_NAME.hashCode();
    private final DataSource dataSource;
    private com.linewell.dataelement.integration.nifi.canvas.runtime.TaskRuntimeStatusService runtimeStatus;
    @org.springframework.beans.factory.annotation.Autowired
    public void setRuntimeStatus(com.linewell.dataelement.integration.nifi.canvas.runtime.TaskRuntimeStatusService service) { runtimeStatus = service; }

    public NifiMutationAspect(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Applies the shared NiFi mutation lock to Magic callbacks. */
    public Object withMutationLock(FailableSupplier<Object, Throwable> action) throws Throwable {
        try (Connection connection = dataSource.getConnection()) {
            String url = connection.getMetaData().getURL().toLowerCase(Locale.ROOT);
            boolean dameng = url.startsWith("jdbc:dm:");
            boolean postgres = url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:kingbase8:")
                    || url.startsWith("jdbc:kingbase:") || url.startsWith("jdbc:vastbase:");
            if (!acquire(connection, dameng, postgres)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "正在保存或部署流程，请等待完成后重试");
            }
            try {
                return action.get();
            } finally {
                try {
                    if (runtimeStatus != null) runtimeStatus.invalidateTenant();
                } finally {
                    if (postgres) executeLock(connection, "SELECT CASE WHEN pg_advisory_unlock(CAST(? AS BIGINT)) THEN 1 ELSE 0 END", PG_LOCK_ID);
                    else if (dameng) executeLock(connection, "SELECT SYS.DBMS_LOCK.RELEASE(?) FROM DUAL", DM_LOCK_ID);
                    else executeLock(connection, "SELECT RELEASE_LOCK(?)", LOCK_NAME);
                }
            }
        }
    }

    private boolean acquire(Connection connection, boolean dameng, boolean postgres) throws Exception {
        // Session advisory locks keep the same connection lifetime as MySQL and
        // DM. CASE preserves the numeric result contract across JDBC drivers.
        if (postgres) return executeLock(connection, "SELECT CASE WHEN pg_try_advisory_lock(CAST(? AS BIGINT)) THEN 1 ELSE 0 END", PG_LOCK_ID) == 1;
        if (!dameng) return executeLock(connection, "SELECT GET_LOCK(?, 0)", LOCK_NAME) == 1;
        // Mode 6 is an exclusive session lock. DM returns 0 for success and 1 for timeout.
        int result = executeLock(connection, "SELECT SYS.DBMS_LOCK.REQUEST(?, 6, 0) FROM DUAL", DM_LOCK_ID);
        if (result == 0) return true;
        if (result == 1) return false;
        throw new IllegalStateException("达梦流程互斥锁申请失败，返回码：" + result);
    }

    private int executeLock(Connection connection, String sql, Object key) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, key);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return -1;
                int status = result.getInt(1);
                return result.wasNull() ? -1 : status;
            }
        }
    }
}
