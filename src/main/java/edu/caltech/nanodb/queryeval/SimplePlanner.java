package edu.caltech.nanodb.queryeval;


import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import edu.caltech.nanodb.expressions.Environment;
import edu.caltech.nanodb.expressions.Expression;
import edu.caltech.nanodb.expressions.FunctionCall;
import edu.caltech.nanodb.expressions.OrderByExpression;

import edu.caltech.nanodb.plannodes.FileScanNode;
import edu.caltech.nanodb.plannodes.HashedGroupAggregateNode;
import edu.caltech.nanodb.plannodes.NestedLoopJoinNode;
import edu.caltech.nanodb.plannodes.PlanNode;
import edu.caltech.nanodb.plannodes.ProjectNode;
import edu.caltech.nanodb.plannodes.RenameNode;
import edu.caltech.nanodb.plannodes.SelectNode;
import edu.caltech.nanodb.plannodes.SimpleFilterNode;
import edu.caltech.nanodb.plannodes.SortNode;

import edu.caltech.nanodb.queryast.FromClause;
import edu.caltech.nanodb.queryast.SelectClause;
import edu.caltech.nanodb.queryast.SelectValue;

import edu.caltech.nanodb.relations.JoinType;
import edu.caltech.nanodb.relations.TableInfo;
import edu.caltech.nanodb.storage.StorageManager;


/**
 * <p>
 * This class generates execution plans for a wide range of SQL
 * <tt>SELECT</tt> statements, supporting joins (inner and left-/right-outer),
 * subqueries in the <tt>FROM</tt> clause, grouping and aggregation,
 * <tt>HAVING</tt> filters, <tt>ORDER BY</tt> clauses, and general projection.
 * </p>
 * <p>
 * The planner is deliberately "simple" in that it does not attempt to reorder
 * joins or otherwise optimize the plan; it simply produces a straightforward,
 * correct plan from the parsed query.  Join optimization is the subject of a
 * later assignment.
 * </p>
 */
public class SimplePlanner implements Planner {

    /** A logging object for reporting anything interesting that happens. */
    private static Logger logger = LogManager.getLogger(SimplePlanner.class);


    /** The storage manager used during query planning. */
    protected StorageManager storageManager;


    /** Sets the server to be used during query planning. */
    @Override
    public void setStorageManager(StorageManager storageManager) {
        if (storageManager == null)
            throw new IllegalArgumentException("storageManager cannot be null");

        this.storageManager = storageManager;
    }


    /**
     * Returns the root of a plan tree suitable for executing the specified
     * query.
     *
     * @param selClause an object describing the query to be performed
     *
     * @return a plan tree for executing the specified query
     */
    @Override
    public PlanNode makePlan(SelectClause selClause,
        List<SelectClause> enclosingSelects) {

        // We don't yet support correlated subqueries that reference an
        // enclosing query's columns.
        if (enclosingSelects != null && !enclosingSelects.isEmpty()) {
            throw new UnsupportedOperationException(
                "Not implemented:  enclosing queries (correlated subqueries)");
        }

        // 1)  Build the plan for the FROM clause.  If there is no FROM clause
        //     at all (e.g. "SELECT 3 + 2 AS five;") the plan starts as null and
        //     the project node handles the constant expressions.
        FromClause fromClause = selClause.getFromClause();
        PlanNode plan = null;
        if (fromClause != null)
            plan = buildFromPlan(fromClause, enclosingSelects);

        // 2)  Apply the WHERE predicate, if present.  The WHERE clause must not
        //     contain aggregate functions.
        Expression whereExpr = selClause.getWhereExpr();
        if (whereExpr != null) {
            validateNoAggregates(whereExpr, "WHERE");
            PlanNode filterNode = addPredicate(plan, whereExpr);
            // Plan any subqueries in the WHERE predicate, using the filter
            // node's environment so that correlated subqueries can resolve
            // references to the outer query's tuple.
            planSubqueries(whereExpr, enclosingSelects,
                filterNode.getEnvironment());
            plan = filterNode;
        }

        // 3)  Handle grouping and aggregation.  We must extract aggregate
        //     function-calls from the SELECT and HAVING clauses, replacing them
        //     with references to computed aggregate columns.
        List<Expression> groupByExprs = selClause.getGroupByExprs();
        Expression havingExpr = selClause.getHavingExpr();

        AggregateProcessor processor = new AggregateProcessor();

        // Process aggregates that appear in the SELECT values.
        List<SelectValue> selectValues = selClause.getSelectValues();
        for (SelectValue sv : selectValues) {
            if (!sv.isExpression())
                continue;

            Expression e = sv.getExpression().traverse(processor);
            sv.setExpression(e);
        }

        // Process aggregates that appear in the HAVING clause.
        Expression newHaving = null;
        if (havingExpr != null) {
            newHaving = havingExpr.traverse(processor);
        }

        Map<String, FunctionCall> aggregates = processor.aggregates;

        // If there is any grouping or aggregation, insert a grouping/aggregate
        // node into the plan.
        if ((groupByExprs != null && !groupByExprs.isEmpty()) ||
            !aggregates.isEmpty()) {

            if (plan == null) {
                throw new IllegalArgumentException(
                    "Cannot compute aggregates without a FROM clause.");
            }

            plan = new HashedGroupAggregateNode(plan, groupByExprs, aggregates);
        }

        // 4)  Apply the HAVING predicate, if present.  This filters the grouped
        //     results, so it goes above the grouping/aggregate node.
        if (newHaving != null) {
            PlanNode havingNode = addPredicate(plan, newHaving);
            planSubqueries(newHaving, enclosingSelects,
                havingNode.getEnvironment());
            plan = havingNode;
        }

        // 5)  Apply the projection, unless this is a trivial "SELECT *".
        if (!selClause.isTrivialProject()) {
            ProjectNode projectNode;
            if (plan == null) {
                // No FROM clause (e.g. "SELECT 3 + 2 AS five;").  Use the
                // leaf-project constructor, which generates a single tuple from
                // the projection spec.
                projectNode = new ProjectNode(selectValues);
            }
            else {
                projectNode = new ProjectNode(plan, selectValues);
            }
            // Plan any subqueries that appear in the SELECT expressions.
            for (SelectValue sv : selectValues) {
                if (sv.isExpression()) {
                    planSubqueries(sv.getExpression(), enclosingSelects,
                        projectNode.getEnvironment());
                }
            }
            plan = projectNode;
        }

        // 6)  Apply ORDER BY, if present.
        List<OrderByExpression> orderByExprs = selClause.getOrderByExprs();
        if (orderByExprs != null && !orderByExprs.isEmpty()) {
            plan = new SortNode(plan, orderByExprs);
        }

        // Every plan returned by a planner must be prepared.
        plan.prepare();
        return plan;
    }


    /**
     * Recursively builds a plan for a {@link FromClause}, which may be a base
     * table, a derived table (subquery), or a join of two other from-clauses.
     *
     * @param fromClause the from-clause to plan
     * @param enclosingSelects the enclosing select clauses (for subqueries)
     * @return the root plan-node for the from-clause
     */
    private PlanNode buildFromPlan(FromClause fromClause,
        List<SelectClause> enclosingSelects) {

        PlanNode plan;

        switch (fromClause.getClauseType()) {

        case BASE_TABLE:
            plan = makeSimpleSelect(fromClause.getTableName(), null,
                enclosingSelects);
            // A base table may be renamed with an alias.
            if (fromClause.isRenamed())
                plan = new RenameNode(plan, fromClause.getResultName());
            break;

        case SELECT_SUBQUERY:
            // A subquery in the FROM clause is planned as its own SELECT, then
            // renamed to the subquery's result name.
            plan = makePlan(fromClause.getSelectClause(), enclosingSelects);
            plan = new RenameNode(plan, fromClause.getResultName());
            break;

        case JOIN_EXPR:
            plan = buildJoinPlan(fromClause, enclosingSelects);
            break;

        default:
            throw new UnsupportedOperationException(
                "Not implemented:  from-clause type " +
                fromClause.getClauseType());
        }

        return plan;
    }


    /**
     * Builds a plan for a join {@link FromClause}, using the nested-loop join
     * plan-node.  Supports inner joins, as well as left- and right-outer joins.
     *
     * @param fromClause the join from-clause
     * @param enclosingSelects the enclosing select clauses (for subqueries)
     * @return the root plan-node for the join
     */
    private PlanNode buildJoinPlan(FromClause fromClause,
        List<SelectClause> enclosingSelects) {

        PlanNode leftPlan =
            buildFromPlan(fromClause.getLeftChild(), enclosingSelects);
        PlanNode rightPlan =
            buildFromPlan(fromClause.getRightChild(), enclosingSelects);

        JoinType joinType = fromClause.getJoinType();

        // The join predicate is computed by the from-clause, handling ON,
        // USING and NATURAL joins uniformly.
        Expression joinExpr = fromClause.getComputedJoinExpr();

        PlanNode joinNode = new NestedLoopJoinNode(leftPlan, rightPlan,
            joinType, joinExpr);

        // For NATURAL joins and USING joins, the from-clause specifies a
        // reduced set of output columns (the shared join columns appear only
        // once).  If such a projection is required, apply it.
        List<SelectValue> joinValues = fromClause.getComputedSelectValues();
        if (joinValues != null) {
            joinNode.prepare();
            joinNode = new ProjectNode(joinNode, joinValues);
        }

        return joinNode;
    }


    /**
     * Adds a selection predicate to a plan.  If the child plan is a
     * {@link SelectNode} that has no predicate yet (e.g. a plain file-scan), we
     * push the predicate down into it; otherwise we wrap the child plan in a
     * {@link SimpleFilterNode}.
     *
     * @param plan the child plan-node to filter
     * @param predicate the selection predicate to apply
     * @return the filtered plan-node
     */
    private PlanNode addPredicate(PlanNode plan, Expression predicate) {
        if (plan == null) {
            throw new IllegalArgumentException(
                "Cannot apply a predicate without a source plan.");
        }
        return new SimpleFilterNode(plan, predicate);
    }


    /**
     * Scans the specified expression for subquery operators (scalar,
     * <tt>IN</tt> and <tt>EXISTS</tt> subqueries), generating an execution plan
     * for each one.  For correlated subqueries, the supplied environment (that
     * of the plan-node that will evaluate the enclosing expression) is wired
     * into the subquery's plan-tree so that outer-column references resolve.
     *
     * @param expr the expression to scan for subqueries
     * @param enclosingSelects the enclosing select clauses
     * @param environment the environment of the evaluating plan-node, used for
     *        correlated subquery evaluation
     */
    private void planSubqueries(Expression expr,
        List<SelectClause> enclosingSelects, Environment environment) {

        if (expr == null)
            return;

        SubqueryPlanner subPlanner =
            new SubqueryPlanner(this, enclosingSelects, environment);
        expr.traverse(subPlanner);
    }


    /**
     * Validates that the specified expression does not contain any aggregate
     * function-calls, throwing an {@link IllegalArgumentException} if it does.
     * This is used to reject aggregates in clauses where they are not allowed
     * (such as the <tt>WHERE</tt> clause).
     *
     * @param expr the expression to validate
     * @param clauseName the name of the clause, for error messages
     */
    private void validateNoAggregates(Expression expr, String clauseName) {
        AggregateProcessor checker = new AggregateProcessor();
        expr.traverse(checker);
        if (!checker.aggregates.isEmpty()) {
            throw new IllegalArgumentException("Aggregate functions are not " +
                "allowed in the " + clauseName + " clause.");
        }
    }


    /**
     * Constructs a simple select plan that reads directly from a table, with
     * an optional predicate for selecting rows.
     * <p>
     * While this method can be used for building up larger <tt>SELECT</tt>
     * queries, the returned plan is also suitable for use in <tt>UPDATE</tt>
     * and <tt>DELETE</tt> command evaluation.  In these cases, the plan must
     * only generate tuples of type {@link edu.caltech.nanodb.storage.PageTuple},
     * so that the command can modify or delete the actual tuple in the file's
     * page data.
     *
     * @param tableName The name of the table that is being selected from.
     *
     * @param predicate An optional selection predicate, or {@code null} if
     *        no filtering is desired.
     *
     * @return A new plan-node for evaluating the select operation.
     */
    @Override
    public SelectNode makeSimpleSelect(String tableName, Expression predicate,
        List<SelectClause> enclosingSelects) {
        if (tableName == null)
            throw new IllegalArgumentException("tableName cannot be null");

        if (enclosingSelects != null && !enclosingSelects.isEmpty()) {
            // If there are enclosing selects, this subquery's predicate may
            // reference an outer query's value, but we don't detect that here.
            logger.warn("Currently we are not clever enough to detect " +
                "correlated subqueries, so expect things are about to break...");
        }

        // Open the table.
        TableInfo tableInfo =
            storageManager.getTableManager().openTable(tableName);

        // Make a SelectNode to read rows from the table, with the specified
        // predicate.
        SelectNode selectNode = new FileScanNode(tableInfo, predicate);
        selectNode.prepare();
        return selectNode;
    }
}
