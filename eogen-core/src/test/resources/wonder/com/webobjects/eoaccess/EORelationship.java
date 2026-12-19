package com.webobjects.eoaccess;

import com.webobjects.foundation.NSArray;
import com.webobjects.foundation.NSMutableArray;

public class EORelationship {
	private String _name;

	private EOEntity _entity;

	private final NSMutableArray<EOJoin> _joins = new NSMutableArray<EOJoin>();

	public String name() {
		return _name;
	}

	public void setName(String name) {
		_name = name;
	}

	public EOEntity entity() {
		return _entity;
	}

	public void setEntity(EOEntity entity) {
		_entity = entity;
	}

	public NSArray<EOJoin> joins() {
		return _joins;
	}

	public void addJoin(EOJoin join) {
		_joins.addObject(join);
	}

	public NSArray<EOAttribute> sourceAttributes() {
		NSMutableArray<EOAttribute> attributes = new NSMutableArray<EOAttribute>();
		for (EOJoin join : _joins) {
			attributes.addObject(join.sourceAttribute());
		}
		return attributes;
	}

	public NSArray<EOAttribute> destinationAttributes() {
		NSMutableArray<EOAttribute> attributes = new NSMutableArray<EOAttribute>();
		for (EOJoin join : _joins) {
			attributes.addObject(join.destinationAttribute());
		}
		return attributes;
	}

	/**
	 * Returns the entity of its joins' destination attributes, as WebObjects
	 * has it.
	 */
	public EOEntity destinationEntity() {
		return _joins.count() == 0 ? null : _joins.objectAtIndex(0).destinationAttribute().entity();
	}
}
