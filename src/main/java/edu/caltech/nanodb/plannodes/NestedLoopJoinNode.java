package edu.caltech.nanodb.plannodes;


import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import edu.caltech.nanodb.expressions.Expression;
import edu.caltech.nanodb.expressions.OrderByExpression;
import edu.caltech.nanodb.expressions.TupleLiteral;
import edu.caltech.nanodb.queryeval.ColumnStats;
import edu.caltech.nanodb.queryeval.PlanCost;
import edu.caltech.nanodb.queryeval.SelectivityEstimator;
import edu.caltech.nanodb.relations.JoinType;
import edu.caltech.nanodb.relations.Tuple;


/**
 * This plan node implements a nested-loop join operation, which can support
 * arbitrary join conditions but is also the slowest join implementation.
 */
public class NestedLoopJoinNode extends ThetaJoinNode {
    /** A logging object for reporting anything interesting that happens. */
    private static Logger logger = LogManager.getLogger(NestedLoopJoinNode.class);


    /** Most recently retrieved tuple of the left relation. */
    private Tuple leftTuple;

    /** Most recently retrieved tuple of the right relation. */
    private Tuple rightTuple;


    /** Set to true when we have exhausted all tuples from our subplans. */
    private boolean done;


    /**
     * For left-outer (and, via swapping, right-outer) joins:  tracks whether
     * the current left tuple has matched at least one right tuple.  If it has
     * not, we must still emit the left tuple padded with NULLs on the right.
     */
    private boolean matchedCurrentLeft;


    public NestedLoopJoinNode(PlanNode leftChild, PlanNode rightChild,
                              JoinType joinType, Expression predicate) {

        super(leftChild, rightChild, joinType, predicate);
    }


    /**
     * Checks if the argument is a plan node tree with the same structure, but not
     * necessarily the same references.
     *
     * @param obj the object to which we are comparing
     */
    @Override
    public boolean equals(Object obj) {

        if (obj instanceof NestedLoopJoinNode) {
            NestedLoopJoinNode other = (NestedLoopJoinNode) obj;

            return predicate.equals(other.predicate) &&
                leftChild.equals(other.leftChild) &&
                rightChild.equals(other.rightChild);
        }

        return false;
    }


    /** Computes the hash-code of the nested-loop plan node. */
    @Override
    public int hashCode() {
        int hash = 7;
        hash = 31 * hash + (predicate != null ? predicate.hashCode() : 0);
        hash = 31 * hash + leftChild.hashCode();
        hash = 31 * hash + rightChild.hashCode();
        return hash;
    }


    /**
     * Returns a string representing this nested-loop join's vital information.
     *
     * @return a string representing this plan-node.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();

        buf.append("NestedLoop[");

        if (predicate != null)
            buf.append("pred:  ").append(predicate);
        else
            buf.append("no pred");

        if (schemaSwapped)
            buf.append(" (schema swapped)");

        buf.append(']');

        return buf.toString();
    }


    /**
     * Creates a copy of this plan node and its subtrees.
     */
    @Override
    protected PlanNode clone() throws CloneNotSupportedException {
        NestedLoopJoinNode node = (NestedLoopJoinNode) super.clone();

        // Clone the predicate.
        if (predicate != null)
            node.predicate = predicate.duplicate();
        else
            node.predicate = null;

        return node;
    }


    /**
     * Nested-loop joins can conceivably produce sorted results in situations
     * where the outer relation is ordered, but we will keep it simple and just
     * report that the results are not ordered.
     */
    @Override
    public List<OrderByExpression> resultsOrderedBy() {
        return null;
    }


    /** True if the node supports position marking. **/
    public boolean supportsMarking() {
        return leftChild.supportsMarking() && rightChild.supportsMarking();
    }


    /** True if the node requires that its left child supports marking. */
    public boolean requiresLeftMarking() {
        return false;
    }


    /** True if the node requires that its right child supports marking. */
    public boolean requiresRightMarking() {
        return false;
    }


    @Override
    public void prepare() {
        // Need to prepare the left and right child-nodes before we can do
        // our own work.
        leftChild.prepare();
        rightChild.prepare();

        // Use the parent class' helper-function to prepare the schema.
        prepareSchemaStats();

        // Estimate the cost of this nested-loop join based on the costs of the
        // two child plan-nodes.  The nested-loop join iterates over all tuples
        // from the right subplan for every tuple from the left subplan, so the
        // number of tuples the join must examine is (leftTuples * rightTuples).
        PlanCost leftCost = leftChild.getCost();
        PlanCost rightCost = rightChild.getCost();

        if (leftCost != null && rightCost != null) {
            // Estimate the fraction of joined tuple-pairs that satisfy the
            // predicate (the join's selectivity).  A missing predicate joins
            // everything (selectivity 1.0).
            float selectivity = 1.0f;
            if (predicate != null) {
                selectivity = SelectivityEstimator.estimateSelectivity(
                    predicate, schema, stats);
            }

            float numTuples =
                leftCost.numTuples * rightCost.numTuples * selectivity;

            // The CPU cost is dominated by examining every pair of tuples, plus
            // the cost of producing the two child inputs.
            float cpuCost = leftCost.cpuCost + rightCost.cpuCost +
                leftCost.numTuples * rightCost.numTuples;

            // The right subplan is re-scanned once per left tuple, so its block
            // IOs are multiplied by the number of left tuples.
            long numBlockIOs = leftCost.numBlockIOs +
                (long) (leftCost.numTuples * rightCost.numBlockIOs);
            long numLargeSeeks = leftCost.numLargeSeeks + rightCost.numLargeSeeks;

            float tupleSize = leftCost.tupleSize + rightCost.tupleSize;

            cost = new PlanCost(numTuples, tupleSize, cpuCost, numBlockIOs,
                numLargeSeeks);
        }
        else {
            cost = null;
        }
    }


    public void initialize() {
        super.initialize();

        done = false;
        leftTuple = null;
        rightTuple = null;
        matchedCurrentLeft = false;
    }


    /**
     * Returns the next joined tuple that satisfies the join condition.
     *
     * @return the next joined tuple that satisfies the join condition.
     */
    public Tuple getNextTuple() {
        if (done)
            return null;

        while (getTuplesToJoin()) {
            if (rightTuple == null) {
                // We have run out of right tuples for the current left tuple.
                // For a left-outer join, if the current left tuple never
                // matched any right tuple, we still emit it padded with NULLs
                // on the right side.
                if (isLeftOuterJoin() && !matchedCurrentLeft) {
                    Tuple result = joinTuples(leftTuple,
                        TupleLiteral.ofSize(rightSchema.numColumns()));
                    // Ensure we don't emit this padded tuple more than once for
                    // this left tuple; advancing to the next left tuple on the
                    // subsequent call is handled by getTuplesToJoin().
                    matchedCurrentLeft = true;
                    return result;
                }
                // Otherwise, skip this null right-tuple and move on.
                continue;
            }

            if (canJoinTuples()) {
                matchedCurrentLeft = true;
                return joinTuples(leftTuple, rightTuple);
            }
        }

        return null;
    }


    /**
     * Returns {@code true} if this node is performing a left-outer join.  We
     * treat {@link JoinType#LEFT_OUTER} as left-outer here; right-outer joins
     * are implemented by the planner swapping the children and using a
     * left-outer join.
     */
    private boolean isLeftOuterJoin() {
        return joinType == JoinType.LEFT_OUTER ||
               joinType == JoinType.RIGHT_OUTER;
    }


    /**
     * This helper function implements the logic that sets {@link #leftTuple}
     * and {@link #rightTuple} based on the nested-loops logic.  After a call,
     * if {@link #leftTuple} is non-null and {@link #rightTuple} is null, that
     * signals that the right relation has been exhausted for the current left
     * tuple (which {@link #getNextTuple} uses to emit outer-join padding).
     *
     * @return {@code true} if the loop should continue (either a new tuple pair
     *         is available, or an outer-join left tuple needs to be flushed), or
     *         {@code false} if all input has been consumed.
     */
    private boolean getTuplesToJoin() {
        // If we have no current left tuple, grab the first one and start the
        // right relation from the beginning.
        if (leftTuple == null) {
            leftTuple = leftChild.getNextTuple();
            if (leftTuple == null) {
                // No tuples at all (or all left tuples consumed).
                done = true;
                return false;
            }
            matchedCurrentLeft = false;
            rightChild.initialize();
            rightTuple = rightChild.getNextTuple();
            return true;
        }

        // We have a current left tuple.  Advance the right relation.
        rightTuple = rightChild.getNextTuple();

        if (rightTuple == null) {
            // The right relation is exhausted for this left tuple.  For a
            // left-outer join that hasn't matched yet, getNextTuple() needs one
            // more iteration with (leftTuple, null) to emit the padded tuple;
            // in that case we leave leftTuple in place and report true so the
            // caller can flush it.  Otherwise, advance to the next left tuple.
            if (isLeftOuterJoin() && !matchedCurrentLeft) {
                // Signal "flush the outer-join left tuple".  Keep the same left
                // tuple; getNextTuple() will set matchedCurrentLeft = true so
                // that the following call advances the left relation.
                return true;
            }

            // Advance to the next left tuple.
            leftTuple = leftChild.getNextTuple();
            if (leftTuple == null) {
                done = true;
                return false;
            }
            matchedCurrentLeft = false;
            rightChild.initialize();
            rightTuple = rightChild.getNextTuple();
        }

        return true;
    }


    private boolean canJoinTuples() {
        // If the predicate was not set, we can always join them!
        if (predicate == null)
            return true;

        environment.clear();
        environment.addTuple(leftSchema, leftTuple);
        environment.addTuple(rightSchema, rightTuple);

        return predicate.evaluatePredicate(environment);
    }


    public void markCurrentPosition() {
        leftChild.markCurrentPosition();
        rightChild.markCurrentPosition();
    }


    public void resetToLastMark() throws IllegalStateException {
        leftChild.resetToLastMark();
        rightChild.resetToLastMark();

        // TODO:  Prepare to reevaluate the join operation for the tuples.
        //        (Just haven't gotten around to implementing this.)
    }


    public void cleanUp() {
        leftChild.cleanUp();
        rightChild.cleanUp();
    }
}
