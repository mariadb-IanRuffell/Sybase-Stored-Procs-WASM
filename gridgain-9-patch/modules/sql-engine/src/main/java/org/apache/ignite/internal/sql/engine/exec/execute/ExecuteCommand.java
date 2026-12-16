/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.execute;

import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.ignite.internal.sql.engine.sql.IgniteSqlExecute;
import org.apache.ignite.internal.tostring.S;
import org.jetbrains.annotations.Nullable;

/**
 * SQL {@code EXECUTE} command: run a compute job and return its result.
 */
public class ExecuteCommand {
    private final String jobClassName;

    private final List<String> units;

    private final @Nullable String args;

    private final @Nullable Colocation colocation;

    /** Where to run a job so that it is next to the data of one table row. */
    public static class Colocation {
        private final String table;

        private final String keyColumn;

        private final Object keyValue;

        /** Constructor. */
        public Colocation(String table, String keyColumn, Object keyValue) {
            this.table = table;
            this.keyColumn = keyColumn;
            this.keyValue = keyValue;
        }

        /** Table name, as written in the statement (parsed like any table name). */
        public String table() {
            return table;
        }

        /** Colocation key column. */
        public String keyColumn() {
            return keyColumn;
        }

        /** Key value: an {@link Integer}, {@link Long}, {@link java.math.BigDecimal} or {@link String}. */
        public Object keyValue() {
            return keyValue;
        }

        @Override
        public String toString() {
            return S.toString(Colocation.class, this);
        }
    }

    /** Constructor. */
    public ExecuteCommand(String jobClassName, List<String> units, @Nullable String args) {
        this(jobClassName, units, args, null);
    }

    /** Constructor. */
    public ExecuteCommand(String jobClassName, List<String> units, @Nullable String args, @Nullable Colocation colocation) {
        this.jobClassName = jobClassName;
        this.units = List.copyOf(units);
        this.args = args;
        this.colocation = colocation;
    }

    /** Creates the command from the AST node. */
    public static ExecuteCommand fromSqlCall(IgniteSqlExecute sqlExecute) {
        String jobClass = sqlExecute.jobClass().getValueAs(String.class);

        assert jobClass != null;

        Colocation colocation = null;

        if (sqlExecute.colocateTable() != null) {
            SqlLiteral value = sqlExecute.keyValue();

            Object key;

            if (value.getTypeName() == SqlTypeName.DECIMAL || value.getTypeName() == SqlTypeName.BIGINT
                    || value.getTypeName() == SqlTypeName.INTEGER) {
                BigDecimal number = value.getValueAs(BigDecimal.class);

                if (number.scale() > 0) {
                    key = number;
                } else if (number.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) >= 0
                        && number.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0) {
                    key = number.intValueExact();
                } else {
                    key = number.longValueExact();
                }
            } else {
                key = value.getValueAs(String.class);
            }

            colocation = new Colocation(
                    sqlExecute.colocateTable().getValueAs(String.class),
                    sqlExecute.keyColumn().getSimple(),
                    key
            );
        }

        return new ExecuteCommand(
                jobClass,
                sqlExecute.units(),
                sqlExecute.args() == null ? null : sqlExecute.args().getValueAs(String.class),
                colocation
        );
    }

    /** Colocation of the job, or {@code null} to run on any node. */
    public @Nullable Colocation colocation() {
        return colocation;
    }

    public String jobClassName() {
        return jobClassName;
    }

    /** Deployment units, each as {@code name:version}. */
    public List<String> units() {
        return units;
    }

    public @Nullable String args() {
        return args;
    }

    @Override
    public String toString() {
        return S.toString(ExecuteCommand.class, this);
    }
}
