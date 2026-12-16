/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.exp.func;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.ignite.internal.sql.engine.api.expressions.RowFactory;
import org.apache.ignite.internal.sql.engine.exec.ExecutionContext;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteCommand;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteCommand.Colocation;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteHandler;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteJobColumns;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteJobColumns.Column;
import org.apache.ignite.internal.sql.engine.sql.fun.IgniteSqlOperatorTable;
import org.apache.ignite.internal.sql.engine.util.Commons;
import org.apache.ignite.internal.sql.engine.util.TypeUtils;
import org.apache.ignite.internal.type.StructNativeType;
import org.apache.ignite.lang.IgniteException;
import org.jetbrains.annotations.Nullable;

/**
 * Implementation of {@link IgniteSqlOperatorTable#EXECUTE_JOB}: submits a compute job, reads one result set from its JSON answer
 * ({@code {"result_sets": [{"columns": [...], "rows": [[...], ...]}, ...]}}) and returns its rows with the declared column types.
 */
public final class ExecuteJobTableFunction<RowT> implements AsyncTableFunction<RowT> {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final Supplier<@Nullable ExecuteHandler> handler;

    private final ExecuteCommand command;

    private final List<Column> columns;

    private final StructNativeType rowSchema;

    private final int resultSet;

    /** Reads the operands, which must all be literals, of an {@code EXECUTE_JOB} call. */
    public ExecuteJobTableFunction(Supplier<@Nullable ExecuteHandler> handler, RexCall call) {
        this.handler = handler;

        List<RexNode> ops = call.operands;

        String jobClass = literal(ops, 0, String.class, true);
        String units = literal(ops, 1, String.class, false);
        String args = literal(ops, 2, String.class, false);
        String columnSpec = literal(ops, 3, String.class, true);
        Integer resultSetNo = literal(ops, 4, Integer.class, true);

        if (resultSetNo < 1) {
            throw new IllegalArgumentException("EXECUTE_JOB: result set number is 1-based");
        }

        this.resultSet = resultSetNo - 1;
        this.columns = ExecuteJobColumns.parse(columnSpec);
        this.rowSchema = TypeUtils.convertStructuredType(ExecuteJobColumns.rowType(Commons.typeFactory(), columns));

        List<String> unitList = new ArrayList<>();

        if (units != null) {
            for (String u : units.split(",")) {
                if (!u.isBlank()) {
                    unitList.add(u.trim());
                }
            }
        }

        Colocation colocation = null;

        if (ops.size() == 8) {
            RexLiteral key = (RexLiteral) ops.get(7);
            Object keyValue;

            if (key.getValue() instanceof BigDecimal) {
                BigDecimal n = (BigDecimal) key.getValue();

                if (n.scale() > 0) {
                    keyValue = n;
                } else if (n.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) >= 0 && n.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0) {
                    keyValue = n.intValueExact();
                } else {
                    keyValue = n.longValueExact();
                }
            } else {
                keyValue = key.getValueAs(String.class);
            }

            colocation = new Colocation(literal(ops, 5, String.class, true), literal(ops, 6, String.class, true), keyValue);
        } else if (ops.size() != 5) {
            throw new IllegalArgumentException("EXECUTE_JOB: give either 5 arguments, or 8 to colocate "
                    + "(job, units, args, columns, result_set, table, key_column, key_value)");
        }

        this.command = new ExecuteCommand(jobClass, unitList, args, colocation);
    }

    private static <T> @Nullable T literal(List<RexNode> ops, int idx, Class<T> type, boolean required) {
        RexNode op = ops.get(idx);

        if (!(op instanceof RexLiteral)) {
            throw new IllegalArgumentException("EXECUTE_JOB: argument " + (idx + 1) + " must be a literal");
        }

        T value = ((RexLiteral) op).getValueAs(type);

        if (value == null && required) {
            throw new IllegalArgumentException("EXECUTE_JOB: argument " + (idx + 1) + " must not be NULL");
        }

        return value;
    }

    /** {@inheritDoc} */
    @Override
    public TableFunctionInstance<RowT> createInstance(ExecutionContext<RowT> ctx) {
        return createInstanceAsync(ctx).join();
    }

    /** {@inheritDoc} */
    @Override
    public CompletableFuture<TableFunctionInstance<RowT>> createInstanceAsync(ExecutionContext<RowT> ctx) {
        ExecuteHandler h = handler.get();

        if (h == null) {
            return CompletableFuture.failedFuture(new IgniteException(org.apache.ignite.lang.ErrorGroups.Common.INTERNAL_ERR,
                    "EXECUTE_JOB is not available: no compute handler is registered"));
        }

        return h.execute(command).thenApply(json -> instanceOf(ctx, json));
    }

    private TableFunctionInstance<RowT> instanceOf(ExecutionContext<RowT> ctx, @Nullable String json) {
        if (json == null || json.isEmpty()) {
            return TableFunctionInstance.empty();
        }

        JsonNode sets;

        try {
            sets = JSON.readTree(json).get("result_sets");
        } catch (Exception e) {
            throw new IllegalArgumentException("EXECUTE_JOB: the job did not return JSON with result_sets", e);
        }

        if (sets == null || !sets.isArray()) {
            throw new IllegalArgumentException("EXECUTE_JOB: the job answer has no \"result_sets\"");
        }

        if (resultSet >= sets.size()) {
            throw new IllegalArgumentException("EXECUTE_JOB: result set " + (resultSet + 1) + " requested but the job returned "
                    + sets.size());
        }

        JsonNode rows = sets.get(resultSet).get("rows");
        RowFactory<RowT> factory = ctx.rowFactoryFactory().create(rowSchema);
        Iterator<JsonNode> it = rows.iterator();

        return new TableFunctionInstance<>() {
            @Override
            public boolean hasNext() {
                return it.hasNext();
            }

            @Override
            public RowT next() {
                JsonNode row = it.next();

                if (row.size() != columns.size()) {
                    throw new IllegalArgumentException("EXECUTE_JOB: the result set has " + row.size() + " columns but "
                            + columns.size() + " were declared");
                }

                Object[] cells = new Object[columns.size()];

                for (int i = 0; i < cells.length; i++) {
                    cells[i] = ExecuteJobColumns.convert(columns.get(i), cell(row.get(i)));
                }

                return factory.create(cells);
            }

            @Override
            public void close() {
            }
        };
    }

    private static @Nullable Object cell(JsonNode n) {
        if (n.isNull()) {
            return null;
        } else if (n.isBoolean()) {
            return n.booleanValue();
        } else if (n.isNumber()) {
            return n.decimalValue();
        } else {
            return n.asText();
        }
    }
}
