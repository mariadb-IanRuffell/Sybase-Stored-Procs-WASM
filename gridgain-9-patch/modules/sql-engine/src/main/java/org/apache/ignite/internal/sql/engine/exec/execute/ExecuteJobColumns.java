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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.type.SqlTypeName;
import org.jetbrains.annotations.Nullable;

/**
 * Column list of the {@code EXECUTE_JOB} table function, written as a string such as
 * {@code 'id INT, name VARCHAR, total DECIMAL(12,2)'}, and the conversion of JSON cell values to those types.
 */
public final class ExecuteJobColumns {
    private static final Pattern COLUMN = Pattern.compile(
            "\\s*([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z]+)\\s*(?:\\(\\s*(\\d+)\\s*(?:,\\s*(\\d+)\\s*)?\\))?\\s*");

    /** One column. */
    public static final class Column {
        private final String name;

        private final SqlTypeName type;

        private final int precision;

        private final int scale;

        Column(String name, SqlTypeName type, int precision, int scale) {
            this.name = name;
            this.type = type;
            this.precision = precision;
            this.scale = scale;
        }

        /** Upper-cased column name. */
        public String name() {
            return name;
        }

        /** SQL type of the column. */
        public SqlTypeName type() {
            return type;
        }
    }

    private ExecuteJobColumns() {
    }

    /** Parses a column list; at least one column is required. */
    public static List<Column> parse(String spec) {
        List<Column> columns = new ArrayList<>();

        for (String part : spec.split(",(?![^(]*\\))")) {
            Matcher m = COLUMN.matcher(part);

            if (!m.matches()) {
                throw new IllegalArgumentException("Bad column definition '" + part.trim() + "' in EXECUTE_JOB column list: "
                        + "expected 'name TYPE', for example 'id INT, name VARCHAR, total DECIMAL(12,2)'");
            }

            String typeName = m.group(2).toUpperCase(Locale.ROOT);
            SqlTypeName type = typeOf(typeName);
            int precision = m.group(3) == null ? RelDataType.PRECISION_NOT_SPECIFIED : Integer.parseInt(m.group(3));
            int scale = m.group(4) == null ? RelDataType.SCALE_NOT_SPECIFIED : Integer.parseInt(m.group(4));

            if (type == SqlTypeName.DECIMAL && precision == RelDataType.PRECISION_NOT_SPECIFIED) {
                precision = 32767;
                scale = 0;
            } else if (type == SqlTypeName.DECIMAL && scale == RelDataType.SCALE_NOT_SPECIFIED) {
                scale = 0;
            }

            columns.add(new Column(m.group(1).toUpperCase(Locale.ROOT), type, precision, scale));
        }

        return columns;
    }

    private static SqlTypeName typeOf(String name) {
        switch (name) {
            case "TINYINT":
                return SqlTypeName.TINYINT;
            case "SMALLINT":
                return SqlTypeName.SMALLINT;
            case "INT":
            case "INTEGER":
                return SqlTypeName.INTEGER;
            case "BIGINT":
                return SqlTypeName.BIGINT;
            case "REAL":
                return SqlTypeName.REAL;
            case "FLOAT":
            case "DOUBLE":
                return SqlTypeName.DOUBLE;
            case "DECIMAL":
            case "NUMERIC":
                return SqlTypeName.DECIMAL;
            case "BOOLEAN":
                return SqlTypeName.BOOLEAN;
            case "VARCHAR":
            case "CHAR":
            case "VARCHAR2":
            case "STRING":
                return SqlTypeName.VARCHAR;
            case "DATE":
                return SqlTypeName.DATE;
            case "TIME":
                return SqlTypeName.TIME;
            case "TIMESTAMP":
            case "DATETIME":
                return SqlTypeName.TIMESTAMP;
            default:
                throw new IllegalArgumentException("Unsupported type '" + name + "' in EXECUTE_JOB column list; use TINYINT, SMALLINT, "
                        + "INT, BIGINT, REAL, DOUBLE, DECIMAL(p,s), BOOLEAN, VARCHAR, DATE, TIME or TIMESTAMP");
        }
    }

    /** Builds the row type of the given columns (all nullable). */
    public static RelDataType rowType(RelDataTypeFactory typeFactory, List<Column> columns) {
        RelDataTypeFactory.Builder builder = typeFactory.builder();

        for (Column c : columns) {
            RelDataType t;

            if (c.type == SqlTypeName.DECIMAL) {
                t = typeFactory.createSqlType(c.type, c.precision, c.scale);
            } else if (c.type == SqlTypeName.VARCHAR || c.type == SqlTypeName.TIMESTAMP || c.type == SqlTypeName.TIME) {
                t = c.precision == RelDataType.PRECISION_NOT_SPECIFIED
                        ? typeFactory.createSqlType(c.type)
                        : typeFactory.createSqlType(c.type, c.precision);
            } else {
                t = typeFactory.createSqlType(c.type);
            }

            builder.add(c.name, typeFactory.createTypeWithNullability(t, true));
        }

        return builder.build();
    }

    /** Converts a value read from the job's JSON to the Java class that the SQL engine expects for the column. */
    public static @Nullable Object convert(Column c, @Nullable Object value) {
        if (value == null) {
            return null;
        }

        try {
            switch (c.type) {
                case TINYINT:
                    return number(value).byteValue();
                case SMALLINT:
                    return number(value).shortValue();
                case INTEGER:
                    return number(value).intValue();
                case BIGINT:
                    return number(value).longValue();
                case REAL:
                    return number(value).floatValue();
                case DOUBLE:
                    return number(value).doubleValue();
                case DECIMAL:
                    return new BigDecimal(value.toString()).setScale(c.scale, java.math.RoundingMode.HALF_UP);
                case BOOLEAN:
                    if (value instanceof Boolean) {
                        return value;
                    }

                    return value instanceof Number ? ((Number) value).intValue() != 0 : Boolean.valueOf(value.toString());
                case DATE:
                    return LocalDate.parse(value.toString().substring(0, 10));
                case TIME:
                    return LocalTime.parse(value.toString());
                case TIMESTAMP:
                    return LocalDateTime.parse(value.toString().replace(' ', 'T'));
                default:
                    return value.toString();
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot convert value '" + value + "' to " + c.type + " for column " + c.name, e);
        }
    }

    private static Number number(Object value) {
        return value instanceof Number ? (Number) value : new BigDecimal(value.toString());
    }
}
