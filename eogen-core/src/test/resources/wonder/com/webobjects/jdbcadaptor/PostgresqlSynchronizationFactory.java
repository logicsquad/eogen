package com.webobjects.jdbcadaptor;

import com.webobjects.eoaccess.EOAttribute;
import com.webobjects.eoaccess.EOEntity;
import com.webobjects.eoaccess.EORelationship;
import com.webobjects.eoaccess.EOSQLExpression;
import com.webobjects.eoaccess.EOSynchronizationFactory;
import com.webobjects.foundation.NSArray;
import com.webobjects.foundation.NSDictionary;
import com.webobjects.foundation.NSMutableArray;

/**
 * The primary key support of Wonder's PostgreSQL plugin, as of Wonder 7.4: a
 * sequence named after the table, which it makes only for a primary key of
 * one column of numbers, and sets to the largest key, but drops whatever the
 * primary key is, with no IF EXISTS. And its primary key constraint, named
 * after the table; a foreign key's constraint, named after the table and the
 * relationship in lower case, and the index that it makes for a foreign key,
 * named after the table and the foreign key's columns, each without the
 * table's schema; and its rename of a table, which leaves the sequence's and
 * the constraints' and indexes' names as they are.
 */
public class PostgresqlSynchronizationFactory extends EOSynchronizationFactory {
	@Override
	public NSArray<EOSQLExpression> primaryKeyConstraintStatementsForEntityGroup(NSArray<EOEntity> entityGroup) {
		EOEntity entity = entityGroup.objectAtIndex(0);
		NSMutableArray<String> columns = new NSMutableArray<String>();
		for (EOAttribute attribute : entity.primaryKeyAttributes()) {
			columns.addObject(attribute.columnName());
		}
		// The constraint is named after the table without its schema.
		String table = entity.externalName();
		return new NSArray<EOSQLExpression>(_expressionForString("ALTER TABLE " + table + " ADD CONSTRAINT " + table.substring(table.indexOf('.') + 1) + "_pk PRIMARY KEY (" + String.join(", ", columns) + ")"));
	}

	@Override
	public NSArray<EOSQLExpression> primaryKeySupportStatementsForEntityGroup(NSArray<EOEntity> entityGroup) {
		NSMutableArray<EOSQLExpression> results = new NSMutableArray<EOSQLExpression>();
		for (EOEntity entity : entityGroup) {
			if (entity.primaryKeyAttributes().count() == 1) {
				EOAttribute attribute = entity.primaryKeyAttributes().objectAtIndex(0);
				if (attribute.adaptorValueType() != EOAttribute.AdaptorNumberType) {
					continue;
				}
				String sequenceName = entity.primaryKeyRootName() + "_seq";
				results.addObject(_expressionForString("CREATE SEQUENCE " + sequenceName));
				results.addObject(_expressionForString("CREATE TEMP TABLE EOF_TMP_TABLE AS SELECT SETVAL('" + sequenceName + "', (SELECT MAX(" + attribute.columnName() + ") FROM " + entity.externalName() + "))"));
				results.addObject(_expressionForString("DROP TABLE EOF_TMP_TABLE"));
				results.addObject(_expressionForString("ALTER TABLE " + entity.externalName() + " ALTER COLUMN " + attribute.columnName() + " SET DEFAULT nextval( '" + sequenceName + "' )"));
			}
		}
		return results;
	}

	@Override
	public NSArray<EOSQLExpression> dropPrimaryKeySupportStatementsForEntityGroup(NSArray<EOEntity> entityGroup) {
		if (entityGroup == null) {
			return new NSArray<EOSQLExpression>();
		}
		NSMutableArray<EOSQLExpression> results = new NSMutableArray<EOSQLExpression>();
		for (EOEntity entity : entityGroup) {
			results.addObject(_expressionForString("DROP SEQUENCE " + entity.primaryKeyRootName() + "_seq CASCADE"));
		}
		return results;
	}

	@Override
	public NSArray<EOSQLExpression> foreignKeyConstraintStatementsForRelationship(EORelationship relationship) {
		NSMutableArray<EOSQLExpression> results = new NSMutableArray<EOSQLExpression>();
		String table = relationship.entity().externalName();
		NSMutableArray<String> columns = new NSMutableArray<String>();
		for (EOAttribute attribute : relationship.sourceAttributes()) {
			columns.addObject(attribute.columnName());
		}
		NSMutableArray<String> destinationColumns = new NSMutableArray<String>();
		for (EOAttribute attribute : relationship.destinationAttributes()) {
			destinationColumns.addObject(attribute.columnName());
		}
		// As PostgresqlExpression's prepareConstraintStatementForRelationship
		// writes it.
		String name = table.substring(table.lastIndexOf('.') + 1);
		results.addObject(_expressionForString("ALTER TABLE " + table + " ADD CONSTRAINT " + name + "_" + relationship.name() + "_fk FOREIGN KEY (" + String.join(", ", columns)
				+ ") REFERENCES " + relationship.destinationEntity().externalName() + " (" + String.join(", ", destinationColumns) + ") DEFERRABLE INITIALLY DEFERRED"));
		results.addObject(_expressionForString("CREATE INDEX " + name + "_" + String.join("_", columns) + "_idx ON " + table + "( " + String.join(", ", columns) + " )"));
		return results;
	}

	@Override
	public NSArray<EOSQLExpression> statementsToRenameTableNamed(String tableName, String newName, NSDictionary<String, String> options) {
		return new NSArray<EOSQLExpression>(_expressionForString("alter table " + tableName + " rename to " + newName));
	}
}
