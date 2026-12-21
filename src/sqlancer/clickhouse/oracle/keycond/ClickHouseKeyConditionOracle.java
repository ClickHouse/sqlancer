package sqlancer.clickhouse.oracle.keycond;

import java.sql.SQLException;
import java.util.List;

import sqlancer.IgnoreMeException;
import sqlancer.Randomly;
import sqlancer.clickhouse.ClickHouseErrors;
import sqlancer.clickhouse.ClickHouseProvider.ClickHouseGlobalState;
import sqlancer.clickhouse.ClickHouseSchema;
import sqlancer.clickhouse.ClickHouseSchema.ClickHouseTable;
import sqlancer.clickhouse.ClickHouseToStringVisitor;
import sqlancer.clickhouse.ast.ClickHouseColumnReference;
import sqlancer.clickhouse.ast.ClickHouseExpression;
import sqlancer.clickhouse.ast.ClickHouseSelect;
import sqlancer.clickhouse.ast.ClickHouseTableReference;
import sqlancer.clickhouse.gen.ClickHouseExpressionGenerator;
import sqlancer.clickhouse.transport.ClickHouseTypedResult;
import sqlancer.clickhouse.transport.ClickHouseTypedResult.Relation;
import sqlancer.common.oracle.TestOracle;
import sqlancer.common.query.ExpectedErrors;

public class ClickHouseKeyConditionOracle implements TestOracle<ClickHouseGlobalState> {

    private final ClickHouseGlobalState state;
    private final ExpectedErrors errors = new ExpectedErrors();

    public ClickHouseKeyConditionOracle(ClickHouseGlobalState state) {
        this.state = state;
        ClickHouseErrors.addExpectedExpressionErrors(errors);
        ClickHouseErrors.addSessionSettingsErrors(errors);
    }

    @Override
    public void check() throws SQLException {
        ClickHouseSchema schema = state.getSchema();
        List<ClickHouseTable> tables = schema.getRandomTableNonEmptyTables().getTables();
        if (tables.isEmpty()) {
            throw new IgnoreMeException();
        }
        ClickHouseTable table = tables.get((int) Randomly.getNotCachedInteger(0, tables.size()));
        ClickHouseTableReference tableRef = new ClickHouseTableReference(table, null);
        List<ClickHouseColumnReference> columns = tableRef.getColumnReferences();
        if (columns.isEmpty()) {
            throw new IgnoreMeException();
        }

        ClickHouseExpressionGenerator gen = new ClickHouseExpressionGenerator(state).allowAggregates(false);
        gen.addColumns(columns);
        ClickHouseExpression predicate = gen.generatePredicate();

        ClickHouseSelect select = new ClickHouseSelect();
        select.setFromClause(tableRef);

        select.setFetchColumns(List.copyOf(columns));
        select.setWhereClause(predicate);

        String baseline = ClickHouseToStringVisitor.asString(select);

        String noPruneBody = MaterializedColumnVisitor.asString(select);
        String noPrune = noPruneBody + " SETTINGS use_skip_indexes = 0, force_primary_key = 0,"
                + " use_query_condition_cache = 0";

        read(baseline).assertMatches(read(noPrune), Relation.BAG);

        if (state.getClickHouseOptions().indexHintEmission && Randomly.getBoolean()) {
            checkIndexHintIsResultNeutral(select, gen, columns);
        }
    }

    private void checkIndexHintIsResultNeutral(ClickHouseSelect select, ClickHouseExpressionGenerator gen,
            List<ClickHouseColumnReference> columns) throws SQLException {
        ClickHouseExpression retained = select.getWhereClause();
        String pinned = " SETTINGS force_primary_key = 0, convert_query_to_cnf = 0, use_query_condition_cache = 0";
        String outerOnly = ClickHouseToStringVisitor.asString(select) + pinned;

        ClickHouseColumnReference hintColumn = columns.get((int) Randomly.getNotCachedInteger(0, columns.size()));
        ClickHouseExpression hintArgument = new sqlancer.clickhouse.ast.ClickHouseBinaryComparisonOperation(hintColumn,
                gen.generateConstant(hintColumn.getColumn().getType()),
                sqlancer.clickhouse.ast.ClickHouseBinaryComparisonOperation.ClickHouseBinaryComparisonOperator
                        .getRandomOperator());
        ClickHouseExpression hint = new sqlancer.clickhouse.ast.ClickHouseWrappedExpression("indexHint(", hintArgument,
                ")");
        select.setWhereClause(new sqlancer.clickhouse.ast.ClickHouseBinaryLogicalOperation(hint, retained,
                sqlancer.clickhouse.ast.ClickHouseBinaryLogicalOperation.ClickHouseBinaryLogicalOperator.AND));
        String hinted = ClickHouseToStringVisitor.asString(select) + pinned;
        select.setWhereClause(new sqlancer.clickhouse.ast.ClickHouseBinaryLogicalOperation(hintArgument, retained,
                sqlancer.clickhouse.ast.ClickHouseBinaryLogicalOperation.ClickHouseBinaryLogicalOperator.AND));
        String bothFilters = ClickHouseToStringVisitor.asString(select) + pinned;
        select.setWhereClause(retained);

        ClickHouseTypedResult outerRows = read(outerOnly);
        ClickHouseTypedResult hintedRows = read(hinted);
        ClickHouseTypedResult bothRows = read(bothFilters);
        bothRows.assertMatches(hintedRows, Relation.SUBBAG);
        hintedRows.assertMatches(outerRows, Relation.SUBBAG);
    }

    private ClickHouseTypedResult read(String query) throws SQLException {
        return ClickHouseTypedResult.read(query, errors, state);
    }

    static final class MaterializedColumnVisitor extends ClickHouseToStringVisitor {

        private int predicateDepth;

        @Override
        public void visit(ClickHouseColumnReference c) {
            if (predicateDepth == 0) {
                super.visit(c);
                return;
            }
            sb.append("materialize(");
            super.visit(c);
            sb.append(")");
        }

        @Override
        public void visit(ClickHouseSelect select, boolean inner) {
            if (inner) {
                sb.append("(");
            }
            sb.append("SELECT ");
            switch (select.getFromOptions()) {
            case DISTINCT:
                sb.append("DISTINCT ");
                break;
            case ALL:
                break;
            default:
                throw new AssertionError(select.getFromOptions());
            }
            visit(select.getFetchColumns());
            List<ClickHouseExpression> fromList = select.getFromList();
            if (fromList != null) {
                sb.append(" FROM ");
                visit(fromList);
            }
            if (select.isFinal()) {
                sb.append(" FINAL");
            }
            if (select.getPrewhereClause() != null) {
                sb.append(" PREWHERE ");
                predicateDepth++;
                try {
                    visit(select.getPrewhereClause());
                } finally {
                    predicateDepth--;
                }
            }
            if (select.getWhereClause() != null) {
                sb.append(" WHERE ");
                predicateDepth++;
                try {
                    visit(select.getWhereClause());
                } finally {
                    predicateDepth--;
                }
            }
            if (!select.getGroupByClause().isEmpty()) {
                sb.append(" GROUP BY ");
                visit(select.getGroupByClause());
            }
            if (select.getHavingClause() != null) {
                sb.append(" HAVING ");
                predicateDepth++;
                try {
                    visit(select.getHavingClause());
                } finally {
                    predicateDepth--;
                }
            }
            if (!select.getOrderByClauses().isEmpty()) {
                sb.append(" ORDER BY ");
                visit(select.getOrderByClauses());
            }
            if (inner) {
                sb.append(")");
            }
        }

        public static String asString(ClickHouseExpression expr) {
            MaterializedColumnVisitor v = new MaterializedColumnVisitor();
            if (expr instanceof ClickHouseSelect) {
                v.visit((ClickHouseSelect) expr, false);
            } else {
                v.visit(expr);
            }
            return v.get();
        }
    }
}
