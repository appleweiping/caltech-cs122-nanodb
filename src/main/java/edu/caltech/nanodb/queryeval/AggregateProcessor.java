package edu.caltech.nanodb.queryeval;


import java.util.HashMap;
import java.util.Map;

import edu.caltech.nanodb.expressions.ColumnName;
import edu.caltech.nanodb.expressions.ColumnValue;
import edu.caltech.nanodb.expressions.Expression;
import edu.caltech.nanodb.expressions.ExpressionProcessor;
import edu.caltech.nanodb.expressions.FunctionCall;
import edu.caltech.nanodb.functions.AggregateFunction;


/**
 * <p>
 * This expression processor scans an expression tree, extracting all aggregate
 * function-calls (e.g. <tt>SUM</tt>, <tt>COUNT</tt>, <tt>MIN</tt>) and
 * replacing them with references to auto-generated column names.  The mapping
 * from generated column-name to the corresponding aggregate function-call is
 * collected in the {@link #aggregates} map, which can then be passed to a
 * {@link edu.caltech.nanodb.plannodes.GroupAggregateNode}.
 * </p>
 * <p>
 * The processor also validates that aggregate functions are not nested inside
 * one another (e.g. <tt>SUM(MAX(a))</tt> is illegal), throwing an
 * {@link IllegalArgumentException} if such a case is detected.
 * </p>
 */
public class AggregateProcessor implements ExpressionProcessor {

    /**
     * Maps each auto-generated aggregate column-name to the aggregate
     * function-call that produces its value.
     */
    public Map<String, FunctionCall> aggregates = new HashMap<>();


    /**
     * Tracks whether we are currently inside an aggregate function-call, so
     * that we can detect (and reject) nested aggregates.
     */
    private boolean insideAggregate = false;


    /** Counter used to generate unique names for aggregate columns. */
    private int aggregateCounter = 0;


    @Override
    public void enter(Expression node) {
        if (node instanceof FunctionCall) {
            FunctionCall call = (FunctionCall) node;
            if (call.getFunction() instanceof AggregateFunction) {
                if (insideAggregate) {
                    throw new IllegalArgumentException(
                        "Aggregate functions cannot be nested within one " +
                        "another; found " + node);
                }
                insideAggregate = true;
            }
        }
    }


    @Override
    public Expression leave(Expression node) {
        if (node instanceof FunctionCall) {
            FunctionCall call = (FunctionCall) node;
            if (call.getFunction() instanceof AggregateFunction) {
                insideAggregate = false;

                // Generate a unique column-name for this aggregate, record the
                // mapping, and replace the aggregate call with a reference to
                // that column.
                String colName = "#A" + aggregateCounter;
                aggregateCounter++;

                aggregates.put(colName, call);

                return new ColumnValue(new ColumnName(colName));
            }
        }

        return node;
    }
}
