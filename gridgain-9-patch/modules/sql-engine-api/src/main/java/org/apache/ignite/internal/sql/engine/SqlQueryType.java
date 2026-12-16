/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Possible query types.
 */
public enum SqlQueryType {
    /** Query. */
    QUERY,

    /** DML. */
    DML,

    /** DDL. */
    DDL,

    /** Explain. */
    EXPLAIN,

    /** Transaction control statements such as {@code START TRANSACTION}, {@code COMMIT},  etc. */
    TX_CONTROL,

    /** Kill statement (such as {@code KILL QUERY <ID>}, {@code KILL TRANSACTION <ID>}, etc.  */
    KILL,

    /** Refresh statistics statement ({@code REFRESH STATISTICS ...}). */
    REFRESH_STATISTICS,

    /** Show. */
    SHOW,

    /** Copy. */
    COPY,

    /**
     * Data Control statements aka RBAC DDL.
     * <ul>
     *     <li>CREATE USER/ROLE</li>
     *     <li>DROP USER/ROLE</li>
     *     <li>GRANT &lt;ROLE&gt;/&lt;PRIVILEGE&gt;</li>
     *     <li>REVOKE &lt;ROLE&gt;/&lt;PRIVILEGE&gt;</li>
     * </ul>
     */
    DCL,

    /** Compute job statement ({@code EXECUTE 'job.class' ...}). */
    EXECUTE,

    ;

    /** A set of statement types that can run only in single statement mode. **/
    public static final Set<SqlQueryType> SINGLE_STMT_TYPES = EnumSet.copyOf(Arrays.stream(values())
            .filter(SqlQueryType::supportsIndependentExecution)
            .collect(Collectors.toList()));

    /** A set of all query types. **/
    public static final Set<SqlQueryType> ALL = EnumSet.allOf(SqlQueryType.class);

    /** A set of types that {@link #hasRowSet() has row set}. Usually represented by SELECT statement. */
    public static final Set<SqlQueryType> HAS_ROW_SET_TYPES = Arrays.stream(values())
            .filter(SqlQueryType::hasRowSet).collect(Collectors.toCollection(() -> EnumSet.noneOf(SqlQueryType.class)));

    /** A set of types that {@link #returnsAffectedRows() returns number of affected rows}. Represented by various DML statements. */
    public static final Set<SqlQueryType> RETURNS_AFFECTED_ROWS_TYPES = Arrays.stream(values())
            .filter(SqlQueryType::returnsAffectedRows).collect(Collectors.toCollection(() -> EnumSet.noneOf(SqlQueryType.class)));

    /**
     * A set of types that {@link #supportsWasApplied() returns boolean indicating whether command was applied or not}. Represented by
     * various DDL statements and operational commands.
     */
    public static final Set<SqlQueryType> SUPPORT_WAS_APPLIED_TYPES = Arrays.stream(values())
            .filter(SqlQueryType::supportsWasApplied).collect(Collectors.toCollection(() -> EnumSet.noneOf(SqlQueryType.class)));

    /**
     * Returns {@code true} if a parse tree of a statement of this type should be cached.
     * Otherwise returns {@code false}.
     */
    public boolean supportsParseResultCaching() {
        switch (this) {
            case QUERY:
            case DML:
                return true;
            case DDL:
            case DCL:
            case EXPLAIN:
            case TX_CONTROL:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type support EXPLAIN PLAN.
     * Otherwise returns {@code false}.
     */
    public boolean supportsExplain() {
        switch (this) {
            case QUERY:
            case DML:
                return true;
            case DDL:
            case DCL:
            case EXPLAIN:
            case TX_CONTROL:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type can be executed as a standalone statement.
     * Otherwise returns {@code false}.
     */
    public boolean supportsIndependentExecution() {
        switch (this) {
            case QUERY:
            case SHOW:
            case DDL:
            case DCL:
            case DML:
            case EXPLAIN:
            case KILL:
            case REFRESH_STATISTICS:
            case COPY:
            case EXECUTE:
                return true;
            case TX_CONTROL:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type support transactions (e.g. can be committed or rollbacked).
     * Otherwise returns {@code false}.
     */
    public boolean supportsTransactions() {
        switch (this) {
            case QUERY:
            case DML:
                return true;
            case TX_CONTROL:
            case DDL:
            case DCL:
            case EXPLAIN:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type supports running inside an explicit transaction.
     * Otherwise returns {@code false}.
     */
    public boolean supportsExplicitTransactions() {
        switch (this) {
            case QUERY:
            case DML:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
            case EXPLAIN:
                return true;
            case DDL:
            case DCL:
            case TX_CONTROL:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Read-only mode used for implicit transaction. If this method returns {@code true}, then implicit transaction
     * is started in read-only mode, otherwise implicit transaction is started in read-write mode.
     *
     * @throws UnsupportedOperationException If a statement of this type does not support implicit transactions.
     */
    public boolean implicitTransactionReadOnlyMode() {
        switch (this) {
            case QUERY:
            case EXPLAIN:
                return true;
            case DML:
                return false;
            case DDL:
            case DCL:
            case TX_CONTROL:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
                throw new UnsupportedOperationException(this + " does not support requesting transaction mode.");
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type produces a row set.
     */
    public boolean hasRowSet() {
        switch (this) {
            case QUERY:
            case EXPLAIN:
            case SHOW:
            case COPY:
            case EXECUTE:
                return true;
            case DML:
            case DDL:
            case DCL:
            case TX_CONTROL:
            case KILL:
            case REFRESH_STATISTICS:
                return false;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a statement of this type produces the number of affected rows.
     */
    public boolean returnsAffectedRows() {
        switch (this) {
            case QUERY:
            case DDL:
            case DCL:
            case EXPLAIN:
            case TX_CONTROL:
            case KILL:
            case REFRESH_STATISTICS:
            case SHOW:
            case COPY:
            case EXECUTE:
                return false;
            case DML:
                return true;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /**
     * Returns {@code true} if a result set for a statement of this type can use {@code wasApplied} flag.
     */
    public boolean supportsWasApplied() {
        switch (this) {
            case QUERY:
            case DML:
            case EXPLAIN:
            case TX_CONTROL:
            case SHOW:
            case COPY:
            case EXECUTE:
                return false;
            case DDL:
            case DCL:
            case KILL:
            case REFRESH_STATISTICS:
                return true;
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    /** Returns a human readable name of this statement type. */
    public String displayName() {
        switch (this) {
            case QUERY:
                return "Query";
            case DML:
                return "DML";
            case DDL:
                return "DDL";
            case DCL:
                return "DCL";
            case EXPLAIN:
                return "Explain";
            case TX_CONTROL:
                return "Transaction control statement";
            case KILL:
                return "Kill";
            case REFRESH_STATISTICS:
                return "Refresh statistics";
            case SHOW:
                return "Show";
            case COPY:
                return "Copy";
            case EXECUTE:
                return "Execute";
            default:
                throw unexpectedSqlQueryType(this);
        }
    }

    private static IllegalStateException unexpectedSqlQueryType(SqlQueryType type) {
        return new IllegalStateException("Unexpected query type:" + type);
    }
}
