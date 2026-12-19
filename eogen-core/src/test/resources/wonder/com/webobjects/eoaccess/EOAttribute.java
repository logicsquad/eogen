package com.webobjects.eoaccess;

public class EOAttribute {
	public static final int AdaptorNumberType = 0;

	public static final int AdaptorCharactersType = 1;

	public static final int AdaptorBytesType = 2;

	public static final int AdaptorDateType = 3;

	private String _name;

	private String _columnName;

	private String _className;

	private EOEntity _entity;

	public String name() {
		return _name;
	}

	public void setName(String name) {
		_name = name;
	}

	public String columnName() {
		return _columnName;
	}

	public void setColumnName(String columnName) {
		_columnName = columnName;
	}

	public EOEntity entity() {
		return _entity;
	}

	/**
	 * Sets the entity that it is an attribute of, as the entity's
	 * {@code addAttribute} does.
	 */
	void _setEntity(EOEntity entity) {
		_entity = entity;
	}

	public String className() {
		return _className;
	}

	public void setClassName(String className) {
		_className = className;
	}

	/**
	 * Returns the kind of value that the attribute's class is, as WebObjects
	 * 5.4.3 has it: bytes, unless it is a number, a string or a date.
	 */
	public int adaptorValueType() {
		if ("java.lang.Number".equals(_className) || "java.math.BigDecimal".equals(_className)) {
			return AdaptorNumberType;
		}
		if ("java.lang.String".equals(_className)) {
			return AdaptorCharactersType;
		}
		if ("com.webobjects.foundation.NSTimestamp".equals(_className)) {
			return AdaptorDateType;
		}
		return AdaptorBytesType;
	}
}
