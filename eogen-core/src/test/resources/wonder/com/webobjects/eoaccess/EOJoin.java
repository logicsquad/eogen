package com.webobjects.eoaccess;

public class EOJoin {
	private final EOAttribute _sourceAttribute;

	private final EOAttribute _destinationAttribute;

	public EOJoin(EOAttribute sourceAttribute, EOAttribute destinationAttribute) {
		_sourceAttribute = sourceAttribute;
		_destinationAttribute = destinationAttribute;
	}

	public EOAttribute sourceAttribute() {
		return _sourceAttribute;
	}

	public EOAttribute destinationAttribute() {
		return _destinationAttribute;
	}
}
