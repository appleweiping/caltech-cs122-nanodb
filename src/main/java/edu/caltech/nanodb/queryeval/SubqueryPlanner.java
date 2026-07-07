package edu.caltech.nanodb.queryeval;


import java.util.ArrayList;
import java.util.List;

import edu.caltech.nanodb.expressions.Environment;
import edu.caltech.nanodb.expressions.Expression;
import edu.caltech.nanodb.expressions.ExpressionProcessor;
import edu.caltech.nanodb.expressions.SubqueryOperator;

import edu.caltech.nanodb.plannodes.PlanNode;
import edu.caltech.nanodb.queryast.SelectClause;


/**
 * <p>
 * This expression processor walks an expression tree looking for
 * {@link SubqueryOperator} nodes (scalar subqueries, <tt>IN</tt> subqueries and
 * <tt>EXISTS</tt> subqueries).  For each subquery it finds, it generates an
 * execution plan for the subquery and stores it on the operator via
 * {@link SubqueryOperator#setSubqueryPlan}.
 * </p>
 * <p>
 * To support correlated subqueries, the processor can be given an
 * {@link Environment} belonging to the plan-node that will evaluate the
 * enclosing predicate.  The subquery's plan-tree has this environment added as a
 * "parent environment", so that column-references in the subquery that resolve
 * to the outer query can be looked up at evaluation time.
 * </p>
 */
public class SubqueryPlanner implements ExpressionProcessor {

    /** The planner used to generate plans for the subqueries. */
    private SimplePlanner planner;


    /**
     * The list of enclosing select-clauses, used so that a subquery can resolve
     * column-references against the outer queries.
     */
    private List<SelectClause> enclosingSelects;


    /**
     * The environment of the plan-node that will evaluate the predicate
     * containing the subqueries.  This is added as a parent environment to each
     * subquery's plan-tree so that correlated evaluation works.  May be
     * {@code null} if no correlation is needed.
     */
    private Environment parentEnvironment;


    /** True if any subquery was found and planned during traversal. */
    private boolean foundSubquery = false;


    public SubqueryPlanner(SimplePlanner planner,
        List<SelectClause> enclosingSelects, Environment parentEnvironment) {

        this.planner = planner;
        this.enclosingSelects = enclosingSelects;
        this.parentEnvironment = parentEnvironment;
    }


    /**
     * Returns {@code true} if this processor planned at least one subquery
     * during the most recent traversal.
     */
    public boolean foundSubquery() {
        return foundSubquery;
    }


    @Override
    public void enter(Expression node) {
        // No action needed on entering a node.
    }


    @Override
    public Expression leave(Expression node) {
        if (node instanceof SubqueryOperator) {
            SubqueryOperator subOp = (SubqueryOperator) node;
            SelectClause subquery = subOp.getSubquery();

            // Build the list of enclosing selects for this subquery:  the outer
            // query's own enclosing selects, plus the outer query itself.
            List<SelectClause> newEnclosing = new ArrayList<>();
            if (enclosingSelects != null)
                newEnclosing.addAll(enclosingSelects);

            // Generate a plan for the subquery.
            PlanNode subplan = planner.makePlan(subquery, newEnclosing);

            // For correlated subqueries, wire the parent environment into the
            // subquery's plan-tree so that outer-column references resolve.
            if (parentEnvironment != null)
                subplan.addParentEnvironmentToPlanTree(parentEnvironment);

            subOp.setSubqueryPlan(subplan);
            foundSubquery = true;
        }

        return node;
    }
}
