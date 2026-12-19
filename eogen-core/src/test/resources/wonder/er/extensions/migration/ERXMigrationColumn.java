package er.extensions.migration;

import java.sql.SQLException;
import java.sql.Types;

import com.webobjects.eoaccess.EOAttribute;
import com.webobjects.eoaccess.EOEntity;
import com.webobjects.foundation.NSDictionary;

public class ERXMigrationColumn {
	private final ERXMigrationTable _table;

	private final String _name;

	private final int _jdbcType;

	private boolean _primaryKey;

	private boolean _new = true;

	protected ERXMigrationColumn(ERXMigrationTable table, String name, int jdbcType, int width, int precision, int scale, boolean allowsNull, String overrideValueType, Object defaultValue) {
		_table = table;
		_name = name;
		_jdbcType = jdbcType;
	}

	public ERXMigrationTable table() {
		return _table;
	}

	public String name() {
		return _name;
	}

	public boolean isPrimaryKey() {
		return _primaryKey;
	}

	public void _setPrimaryKey(boolean primaryKey) {
		_primaryKey = primaryKey;
	}

	public boolean isNew() {
		return _new;
	}

	public void _setNew(boolean isNew) {
		_new = isNew;
	}

	public EOAttribute _newAttribute() {
		return _newAttribute(_table._blankEntity());
	}

	/**
	 * Returns an attribute for the column, whose class comes from its type, as
	 * WebObjects 5.4.3's {@code JDBCAdaptor.createAttribute} has it for the
	 * types that it maps to a number, a string or a date, and otherwise
	 * {@code NSData}, as for {@code Types.OTHER}, the type that
	 * {@code existingColumnNamed} gives a column.
	 */
	public EOAttribute _newAttribute(EOEntity entity) {
		EOAttribute attribute = new EOAttribute();
		attribute.setName(_name);
		attribute.setColumnName(_name);
		attribute.setClassName(_className(_jdbcType));
		entity.addAttribute(attribute);
		return attribute;
	}

	private static String _className(int jdbcType) {
		switch (jdbcType) {
		case Types.BIT:
		case Types.TINYINT:
		case Types.SMALLINT:
		case Types.INTEGER:
		case Types.BIGINT:
		case Types.FLOAT:
		case Types.REAL:
		case Types.DOUBLE:
			return "java.lang.Number";
		case Types.NUMERIC:
		case Types.DECIMAL:
			return "java.math.BigDecimal";
		case Types.CHAR:
		case Types.VARCHAR:
		case Types.LONGVARCHAR:
		case Types.CLOB:
			return "java.lang.String";
		case Types.DATE:
		case Types.TIME:
		case Types.TIMESTAMP:
			return "com.webobjects.foundation.NSTimestamp";
		default:
			return "com.webobjects.foundation.NSData";
		}
	}

	public void setDefaultValue(Object defaultValue) {
	}

	public void create() throws SQLException {
	}

	public void delete() throws SQLException {
	}

	public void renameTo(String newName) throws SQLException {
	}

	public void setAllowsNull(boolean allowsNull) throws SQLException {
	}

	public void setDataType(int jdbcType, int scale, int precision, int width, NSDictionary options) throws SQLException {
	}

	public void setWidthType(int jdbcType, int width, NSDictionary options) throws SQLException {
	}

	public void setNumericType(int jdbcType, int scale, int precision, NSDictionary options) throws SQLException {
	}
}
