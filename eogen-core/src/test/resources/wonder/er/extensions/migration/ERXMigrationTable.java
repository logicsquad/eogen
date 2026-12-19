package er.extensions.migration;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Types;

import com.webobjects.eoaccess.EOAttribute;
import com.webobjects.eoaccess.EOEntity;
import com.webobjects.eoaccess.EOJoin;
import com.webobjects.eoaccess.EORelationship;
import com.webobjects.eoaccess.EOSQLExpression;
import com.webobjects.eoaccess.EOSynchronizationFactory;
import com.webobjects.foundation.NSArray;
import com.webobjects.foundation.NSData;
import com.webobjects.foundation.NSDictionary;
import com.webobjects.foundation.NSMutableArray;
import com.webobjects.foundation.NSTimestamp;

import er.extensions.jdbc.ERXJDBCUtilities;
import er.extensions.jdbc.ERXSQLHelper;

public class ERXMigrationTable {
	private final ERXMigrationDatabase _database;

	private final NSMutableArray<ERXMigrationColumn> _columns = new NSMutableArray<ERXMigrationColumn>();

	private String _name;

	private boolean _new = true;

	protected ERXMigrationTable(ERXMigrationDatabase database, String name) {
		_database = database;
		_name = name;
	}

	public String name() {
		return _name;
	}

	public void _setName(String name) {
		_name = name;
	}

	public void _setNew(boolean isNew) {
		_new = isNew;
	}

	public EOEntity _blankEntity() {
		EOEntity entity = new EOEntity();
		entity.setExternalName(_name);
		entity.setName("ERXMigrationTable_" + _name);
		return entity;
	}

	public EOEntity _newEntity() {
		EOEntity entity = _blankEntity();
		NSMutableArray<EOAttribute> primaryKeyAttributes = new NSMutableArray<EOAttribute>();
		for (ERXMigrationColumn column : _columns) {
			EOAttribute attribute = column._newAttribute(entity);
			if (column.isPrimaryKey()) {
				primaryKeyAttributes.addObject(attribute);
			}
		}
		entity.setPrimaryKeyAttributes(primaryKeyAttributes);
		return entity;
	}

	public ERXMigrationColumn existingColumnNamed(String name) {
		for (ERXMigrationColumn column : _columns) {
			if (column.name().equalsIgnoreCase(name)) {
				return column;
			}
		}
		if (_new) {
			throw new IllegalStateException("You requested the column named '" + name + "' in the table '" + _name + "', but that column hasn't been created yet.");
		}
		ERXMigrationColumn column;
		try {
			column = _newColumn(name, Types.OTHER, 0, 0, 0, false, null, null, false);
		} catch (SQLException e) {
			throw new IllegalStateException("This should never have executed a database operation.", e);
		}
		column._setNew(false);
		return column;
	}

	public ERXMigrationColumn _newColumn(String name, int jdbcType, int width, int precision, int scale, boolean allowsNull, String overrideValueType, Object defaultValue, boolean autocreate)
			throws SQLException {
		ERXMigrationColumn column = new ERXMigrationColumn(this, name, jdbcType, width, precision, scale, allowsNull, overrideValueType, defaultValue);
		_columns.addObject(column);
		if (autocreate) {
			column.create();
		}
		return column;
	}

	/**
	 * Makes a column of a type, as the calls that make one do, but never runs
	 * a statement to add it to a table that exists.
	 */
	private ERXMigrationColumn _column(String name, int jdbcType) throws SQLException {
		return _newColumn(name, jdbcType, 0, 0, 0, true, null, null, false);
	}

	private void _execute(NSArray<EOSQLExpression> expressions) throws SQLException {
		ERXJDBCUtilities.executeUpdateScript(_database.adaptorChannel(), ERXMigrationDatabase._stringsForExpressions(expressions));
	}

	public ERXMigrationColumn newColumn(String name, int jdbcType, int width, int precision, int scale, boolean allowsNull, String overrideValueType) throws SQLException {
		return _column(name, jdbcType);
	}

	public ERXMigrationColumn newColumn(String name, int jdbcType, int width, int precision, int scale, boolean allowsNull, String overrideValueType, Object defaultValue) throws SQLException {
		return _column(name, jdbcType);
	}

	public ERXMigrationColumn newStringColumn(String name, int width, boolean allowsNull) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newStringColumn(String name, int width, boolean allowsNull, String defaultValue) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newStringColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newStringColumn(String name, boolean allowsNull, String defaultValue) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newLargeStringColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.LONGVARCHAR);
	}

	public ERXMigrationColumn newIntegerColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntegerColumn(String name, boolean allowsNull, Integer defaultValue) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntegerColumn(String name, int scale, boolean allowsNull) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntegerColumn(String name, int scale, boolean allowsNull, Integer defaultValue) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntegerColumn(String name, int scale, int precision, boolean allowsNull) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntegerColumn(String name, int scale, int precision, boolean allowsNull, Object defaultValue) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newSmallIntegerColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.SMALLINT);
	}

	public ERXMigrationColumn newSmallIntegerColumn(String name, boolean allowsNull, Short defaultValue) throws SQLException {
		return _column(name, Types.SMALLINT);
	}

	public ERXMigrationColumn newBigIntegerColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.BIGINT);
	}

	public ERXMigrationColumn newBigIntegerColumn(String name, boolean allowsNull, Long defaultValue) throws SQLException {
		return _column(name, Types.BIGINT);
	}

	public ERXMigrationColumn newFloatColumn(String name, int precision, int scale, boolean allowsNull) throws SQLException {
		return _column(name, Types.FLOAT);
	}

	public ERXMigrationColumn newFloatColumn(String name, int precision, int scale, boolean allowsNull, Float defaultValue) throws SQLException {
		return _column(name, Types.FLOAT);
	}

	public ERXMigrationColumn newDoubleColumn(String name, int precision, int scale, boolean allowsNull) throws SQLException {
		return _column(name, Types.DOUBLE);
	}

	public ERXMigrationColumn newDoubleColumn(String name, int precision, int scale, boolean allowsNull, Double defaultValue) throws SQLException {
		return _column(name, Types.DOUBLE);
	}

	public ERXMigrationColumn newBigDecimalColumn(String name, int precision, int scale, boolean allowsNull) throws SQLException {
		return _column(name, Types.DECIMAL);
	}

	public ERXMigrationColumn newBigDecimalColumn(String name, int precision, int scale, boolean allowsNull, BigDecimal defaultValue) throws SQLException {
		return _column(name, Types.DECIMAL);
	}

	public ERXMigrationColumn newBooleanColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newBooleanColumn(String name, boolean allowsNull, Boolean defaultValue) throws SQLException {
		return _column(name, Types.VARCHAR);
	}

	public ERXMigrationColumn newIntBooleanColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newIntBooleanColumn(String name, boolean allowsNull, Boolean defaultValue) throws SQLException {
		return _column(name, Types.INTEGER);
	}

	public ERXMigrationColumn newFlagBooleanColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.BOOLEAN);
	}

	public ERXMigrationColumn newFlagBooleanColumn(String name, boolean allowsNull, Boolean defaultValue) throws SQLException {
		return _column(name, Types.BOOLEAN);
	}

	public ERXMigrationColumn newClobColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.CLOB);
	}

	public ERXMigrationColumn newBlobColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.BLOB);
	}

	public ERXMigrationColumn newBlobColumn(String name, int width, boolean allowsNull) throws SQLException {
		return _column(name, Types.BLOB);
	}

	public ERXMigrationColumn newBlobColumn(String name, int width, boolean allowsNull, NSData defaultValue) throws SQLException {
		return _column(name, Types.BLOB);
	}

	public ERXMigrationColumn newTimestampColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.TIMESTAMP);
	}

	public ERXMigrationColumn newTimestampColumn(String name, boolean allowsNull, NSTimestamp defaultValue) throws SQLException {
		return _column(name, Types.TIMESTAMP);
	}

	public ERXMigrationColumn newDateColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.DATE);
	}

	public ERXMigrationColumn newDateColumn(String name, boolean allowsNull, NSTimestamp defaultValue) throws SQLException {
		return _column(name, Types.DATE);
	}

	public ERXMigrationColumn newTimeColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.TIME);
	}

	public ERXMigrationColumn newIpAddressColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.OTHER);
	}

	public ERXMigrationColumn newIpAddressColumn(String name, boolean allowsNull, String defaultValue) throws SQLException {
		return _column(name, Types.OTHER);
	}

	public ERXMigrationColumn newUuidColumn(String name, boolean allowsNull) throws SQLException {
		return _column(name, Types.BINARY);
	}

	public void create() throws SQLException {
		if (_new) {
			_execute(_database.synchronizationFactory().createTableStatementsForEntityGroup(new NSArray<EOEntity>(_newEntity())));
			_new = false;
		}
	}

	public void drop() throws SQLException {
		_execute(_database.synchronizationFactory().dropTableStatementsForEntityGroup(new NSArray<EOEntity>(_blankEntity())));
		_database._tableDropped(this);
	}

	@SuppressWarnings("unchecked")
	public NSArray<EOSQLExpression> _renameToExpressions(String newName) {
		NSArray<EOSQLExpression> expressions = _database.synchronizationFactory().statementsToRenameTableNamed(name(), newName, NSDictionary.EmptyDictionary);
		ERXMigrationDatabase._ensureNotEmpty(expressions, "rename table", true);
		return expressions;
	}

	public void renameTo(String newName) throws SQLException {
		_execute(_renameToExpressions(newName));
		_setName(newName);
	}

	public void setPrimaryKey(String columnName) throws SQLException {
		setPrimaryKey(existingColumnNamed(columnName));
	}

	public void setPrimaryKey(String... columnNames) throws SQLException {
		ERXMigrationColumn[] columns = new ERXMigrationColumn[columnNames.length];
		for (int i = 0; i < columnNames.length; i++) {
			columns[i] = existingColumnNamed(columnNames[i]);
		}
		setPrimaryKey(columns);
	}

	public void setPrimaryKey(ERXMigrationColumn... columns) throws SQLException {
		setPrimaryKey(!_new, columns);
	}

	/**
	 * Adds the primary key's constraint, and then its support, as Wonder's
	 * does.
	 */
	public void setPrimaryKey(boolean create, ERXMigrationColumn... columns) throws SQLException {
		for (ERXMigrationColumn column : _columns) {
			column._setPrimaryKey(false);
		}
		for (ERXMigrationColumn column : columns) {
			column._setPrimaryKey(true);
		}
		if (create) {
			EOSynchronizationFactory schemaGeneration = _database.synchronizationFactory();
			EOEntity entity = _blankEntity();
			NSMutableArray<EOAttribute> attributes = new NSMutableArray<EOAttribute>();
			for (ERXMigrationColumn column : columns) {
				attributes.addObject(column._newAttribute(entity));
			}
			entity.setPrimaryKeyAttributes(attributes);
			NSArray<EOSQLExpression> expressions = schemaGeneration.primaryKeyConstraintStatementsForEntityGroup(new NSArray<EOEntity>(entity));
			ERXMigrationDatabase._ensureNotEmpty(expressions, "add primary key", true);
			_execute(expressions.arrayByAddingObjectsFromArray(schemaGeneration.primaryKeySupportStatementsForEntityGroup(new NSArray<EOEntity>(entity))));
		}
	}

	public void dropPrimaryKey(ERXMigrationColumn... columns) throws SQLException {
	}

	public void addUniqueIndex(String columnName) throws SQLException {
	}

	public void addUniqueIndex(String indexName, String columnName) throws SQLException {
	}

	public void addUniqueIndex(String indexName, String columnName, int width) throws SQLException {
	}

	public void addUniqueIndex(String indexName, ERXMigrationColumn... columns) throws SQLException {
	}

	public void addUniqueIndex(String indexName, ERXSQLHelper.ColumnIndex... columnIndexes) throws SQLException {
	}

	public void addUniqueIndex(boolean create, String indexName, ERXSQLHelper.ColumnIndex... columnIndexes) throws SQLException {
	}

	public void addIndex(String columnName) throws SQLException {
	}

	public void addIndex(String indexName, String columnName) throws SQLException {
	}

	public void addIndex(String indexName, String columnName, int width) throws SQLException {
	}

	public void addIndex(String indexName, ERXMigrationColumn... columns) throws SQLException {
	}

	public void addIndex(String indexName, ERXSQLHelper.ColumnIndex... columnIndexes) throws SQLException {
	}

	public void addIndex(boolean create, String indexName, ERXSQLHelper.ColumnIndex... columnIndexes) throws SQLException {
	}

	public void addIndex(ERXMigrationIndex index) throws SQLException {
	}

	public void addIndex(boolean create, ERXMigrationIndex index) throws SQLException {
	}

	/**
	 * Returns a relationship that joins columns, as Wonder's does for
	 * {@code addForeignKey}: from an entity of the source columns' table to one
	 * of the destination columns', whose primary key they are, named after the
	 * first column of each.
	 */
	public EORelationship _newRelationship(ERXMigrationColumn[] sourceColumns, ERXMigrationColumn[] destinationColumns) {
		if (sourceColumns.length != destinationColumns.length) {
			throw new IllegalArgumentException("The number of source columns must match the number of destination columns.");
		}
		EOEntity sourceEntity = sourceColumns[0].table()._blankEntity();
		EOEntity destinationEntity = destinationColumns[0].table()._blankEntity();
		NSMutableArray<EOAttribute> sourceAttributes = new NSMutableArray<EOAttribute>();
		NSMutableArray<EOAttribute> destinationAttributes = new NSMutableArray<EOAttribute>();
		for (int i = 0; i < sourceColumns.length; i++) {
			sourceAttributes.addObject(sourceColumns[i]._newAttribute(sourceEntity));
			destinationAttributes.addObject(destinationColumns[i]._newAttribute(destinationEntity));
		}
		destinationEntity.setPrimaryKeyAttributes(destinationAttributes);
		EORelationship relationship = new EORelationship();
		relationship.setName(sourceAttributes.objectAtIndex(0).name() + "_" + destinationAttributes.objectAtIndex(0).name());
		relationship.setEntity(sourceEntity);
		for (int i = 0; i < sourceAttributes.count(); i++) {
			relationship.addJoin(new EOJoin(sourceAttributes.objectAtIndex(i), destinationAttributes.objectAtIndex(i)));
		}
		return relationship;
	}

	public NSArray<EOSQLExpression> _addForeignKeyExpressions(ERXMigrationColumn[] sourceColumns, ERXMigrationColumn[] destinationColumns) {
		NSArray<EOSQLExpression> expressions = _database.synchronizationFactory().foreignKeyConstraintStatementsForRelationship(_newRelationship(sourceColumns, destinationColumns));
		ERXMigrationDatabase._ensureNotEmpty(expressions, "add foreign key", false);
		return expressions;
	}

	public void addForeignKey(String sourceColumnName, String destinationTableName, String destinationColumnName) throws SQLException {
		addForeignKey(existingColumnNamed(sourceColumnName), _database.existingColumnNamed(destinationTableName, destinationColumnName));
	}

	public void addForeignKey(String sourceColumnName, ERXMigrationColumn destinationColumn) throws SQLException {
		addForeignKey(existingColumnNamed(sourceColumnName), destinationColumn);
	}

	public void addForeignKey(ERXMigrationColumn sourceColumn, ERXMigrationColumn destinationColumn) throws SQLException {
		addForeignKey(!_new, sourceColumn, destinationColumn);
	}

	public void addForeignKey(ERXMigrationColumn[] sourceColumns, ERXMigrationColumn[] destinationColumns) throws SQLException {
		addForeignKey(!_new, sourceColumns, destinationColumns);
	}

	public void addForeignKey(boolean create, ERXMigrationColumn sourceColumn, ERXMigrationColumn destinationColumn) throws SQLException {
		addForeignKey(create, new ERXMigrationColumn[] { sourceColumn }, new ERXMigrationColumn[] { destinationColumn });
	}

	/**
	 * Adds a foreign key to a table that exists, as Wonder's does. Wonder adds
	 * one to a new table once it creates the table, but a migration's foreign
	 * keys come once every table that they need exists, so this one doesn't.
	 */
	public void addForeignKey(boolean create, ERXMigrationColumn[] sourceColumns, ERXMigrationColumn[] destinationColumns) throws SQLException {
		if (create) {
			NSArray<EOSQLExpression> expressions = _addForeignKeyExpressions(sourceColumns, destinationColumns);
			if (expressions != null) {
				_execute(expressions);
			}
		}
	}
}
