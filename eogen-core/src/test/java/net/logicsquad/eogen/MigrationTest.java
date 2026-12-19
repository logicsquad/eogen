package net.logicsquad.eogen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.logicsquad.eogen.migration.MigrationOptions;
import net.logicsquad.eogen.migration.MigrationResult;
import net.logicsquad.eogen.migration.MigrationResult.ModelMigration;
import net.logicsquad.eogen.migration.MigrationResult.Status;

/**
 * Generates migrations for a copy of the fixture project, whose Shop model
 * has one migration, {@code Shop0}, after changing its model in one way at a
 * time, and compares them with the earlier version of the model, a copy of
 * the fixture's. Each migration must compile against stubs of Project
 * Wonder's API, but at its gaps. Those that drop or rename a table also run,
 * with the stubs, on a {@link FakeDatabase}.
 */
class MigrationTest {
	/**
	 * The stub of the statements of Wonder's PostgreSQL plugin.
	 */
	private static final String POSTGRESQL = "com.webobjects.jdbcadaptor.PostgresqlSynchronizationFactory";

	/**
	 * The stub of the statements of a plugin that has none of its own.
	 */
	private static final String NO_PLUGIN = "com.webobjects.eoaccess.EOSynchronizationFactory";

	private static final String ORDER = "Shop.eomodeld/Order.plist";

	private static final String ORDER_LINE = "Shop.eomodeld/OrderLine.plist";

	private static final String PRODUCT = "Shop.eomodeld/Product.plist";

	private static final String ATTRIBUTES = "    attributes = (\n";

	@TempDir
	Path temp;

	private FixtureProject fixture;

	private Path earlier;

	@BeforeEach
	void copyFixture() throws IOException {
		fixture = FixtureProject.copyTo(temp);
		earlier = temp.resolve("earlier");
		FixtureProject.copyTree(fixture.resolve("src/main/resources"), earlier);
		Path existing = fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java");
		Files.createDirectories(existing.getParent());
		Files.write(existing, Arrays.asList("package com.example.shop.migrations;", "", "public class Shop0 {", "}"));
	}

	@AfterEach
	void releaseJars() throws IOException {
		Jars.release(temp);
	}

	@Test
	void writesNothingWhenNoTableChanged() throws Exception {
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getModel, ModelMigration::getStatus).containsExactly(tuple("Shop", Status.UNCHANGED));
		assertThat(result.getSince()).isEqualTo("the models in " + earlier.toString().replace(File.separatorChar, '/'));
		assertThat(fixture.resolve("src/main/java/com/example/shop/migrations/Shop1.java")).doesNotExist();
	}

	@Test
	void writesNothingForAChangeThatNoTableHas() throws Exception {
		// A class property, a fetch specification or a rename of an attribute
		// alone leaves the tables as they are.
		edit(ORDER, "classProperties = (currency, customer, customerName, lines, note, placed, total);", "classProperties = (currency, customer, lines, note, placed, total);");
		edit(ORDER, "name = currencyCode;", "name = currencyCodeString;");
		edit(ORDER, "attributesUsedForLocking = (currencyCode,", "attributesUsedForLocking = (currencyCodeString,");
		edit(ORDER, "sourceAttribute = currencyCode;", "sourceAttribute = currencyCodeString;");
		assertThat(generate().getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
	}

	@Test
	void addsAColumnThatAllowsNull() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		MigrationResult result = generate();
		ModelMigration migration = created(result);
		assertThat(migration.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		assertThat(migration.getNumber()).isEqualTo(1);
		assertThat(migration.isFirst()).isFalse();
		assertThat(migration.getFile()).isEqualTo(fixture.resolve("src/main/java/com/example/shop/migrations/Shop1.java").toFile());
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newStringColumn(\"gift_message\", 100, ALLOWS_NULL);");
		assertThat(read(result)).contains("package com.example.shop.migrations;", "public class Shop1 extends ERXMigrationDatabase.Migration {",
				" * <li>Adds gift_message to shop_order.</li>");
		assertCompilesButAtGaps(result);
	}

	@Test
	void leavesAGapForTheValueOfANewColumnThatDoesNotAllowNull() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = N; columnName = channel; name = channel; prototypeName = varchar100; }, \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: shop_order may have rows, which need a value for channel, a new column that doesn't",
				"// allow null. Replace EOGEN_GAP with it.",
				"orderTable.newStringColumn(\"channel\", 100, NOT_NULL, EOGEN_GAP);");
		assertThat(result.getFindings()).hasSize(1);
		Finding gap = result.getFindings().get(0);
		assertThat(gap.getSeverity()).isEqualTo(Finding.Severity.WARNING);
		assertThat(gap.getCode()).isEqualTo(Finding.MIGRATION_GAP);
		assertThat(gap.getFile()).isEqualTo("src/main/java/com/example/shop/migrations/Shop1.java");
		assertThat(gap.getModel()).isEqualTo("Shop");
		assertThat(gap.getEntity()).isEqualTo("Order");
		assertThat(gap.getObject()).isEqualTo("column channel");
		assertThat(gap.getMessage()).isEqualTo("src/main/java/com/example/shop/migrations/Shop1.java:" + gap.getLine()
				+ ": shop_order may have rows, which need a value for channel, a new column that doesn't allow null.");
		assertThat(lines(result).get(gap.getLine() - 1)).contains("EOGEN_GAP);");
		assertThat(created(result).getGaps()).isEqualTo(1);
		assertCompilesButAtGaps(result);
	}

	@Test
	void givesANewColumnItsAttributesDefault() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = N; columnName = channel; name = channel; prototypeName = varchar100; userInfo = {default = web; }; }, \n"
				+ "        {allowsNull = N; columnName = gift; name = gift; prototypeName = boolean; userInfo = {default = false; }; }, \n"
				+ "        {allowsNull = N; columnName = discount; name = discount; prototypeName = amount; userInfo = {default = \"0.00\"; }; }, \n"
				+ "        {allowsNull = N; columnName = updated; name = updated; prototypeName = dateTime; userInfo = {default = now; }; }, \n"
				+ "        {allowsNull = N; columnName = priority; name = priority; prototypeName = intNumber; userInfo = {default = 3; }; }, \n");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newStringColumn(\"channel\", 100, NOT_NULL, \"web\");",
				"orderTable.newBigDecimalColumn(\"discount\", 12, 2, NOT_NULL, new BigDecimal(\"0.00\"));",
				"orderTable.newBooleanColumn(\"gift\", NOT_NULL, false);",
				"orderTable.newIntegerColumn(\"priority\", NOT_NULL, 3);",
				"orderTable.newTimestampColumn(\"updated\", NOT_NULL, ERXTimestampUtilities.timestampForString(\"now\"));");
		assertThat(read(result)).contains("import java.math.BigDecimal;", "import er.extensions.foundation.ERXTimestampUtilities;");
		assertCompilesButAtGaps(result);
	}

	@Test
	void deletesARemovedColumn() throws Exception {
		edit(ORDER, "        {columnName = note; name = note; prototypeName = longText; }, \n", "");
		edit(ORDER, "lines, note, placed", "lines, placed");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.existingColumnNamed(\"note\").delete();");
		assertCompilesButAtGaps(result);
	}

	@Test
	void renamesTheColumnOfAnAttributeThatKeepsItsName() throws Exception {
		edit(ORDER, "{columnName = note; name = note;", "{columnName = remarks; name = note;");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.existingColumnNamed(\"note\").renameTo(\"remarks\");");
		assertCompilesButAtGaps(result);
	}

	@Test
	void asksWhetherAColumnDroppedWhileAnotherIsAddedIsRenamed() throws Exception {
		edit(ORDER, "{columnName = note; name = note; prototypeName = longText; }", "{allowsNull = Y; columnName = remarks; name = remarks; prototypeName = longText; }");
		edit(ORDER, "lines, note, placed", "lines, placed, remarks");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newLargeStringColumn(\"remarks\", ALLOWS_NULL);",
				"// TODO eogen: Is remarks, a new column in shop_order, note renamed? Then replace the lines that add",
				"// remarks and delete note with:",
				"// orderTable.existingColumnNamed(\"note\").renameTo(\"remarks\");",
				"// Either way, delete this line.",
				"EOGEN_GAP;",
				"orderTable.existingColumnNamed(\"note\").delete();");
		assertThat(result.getFindings()).extracting(Finding::getObject).containsExactly("column note");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Of several new columns, the gap has a placeholder for the name of the one
	 * that it is, in no quotes, so that the call doesn't compile without it.
	 */
	@Test
	void asksWhichOfSeveralNewColumnsADroppedOneIsRenamed() throws Exception {
		edit(ORDER, "{columnName = note; name = note; prototypeName = longText; }",
				"{allowsNull = Y; columnName = hint; name = hint; prototypeName = longText; }, \n        {allowsNull = Y; columnName = remarks; name = remarks; prototypeName = longText; }");
		edit(ORDER, "lines, note, placed", "lines, placed, remarks");
		assertThat(upgrade(generate())).containsSubsequence(
				"// TODO eogen: Is one of hint, remarks, new columns in shop_order, note renamed? Then, with its new",
				"// name for <new>, replace the lines that add it and delete note with:",
				"// orderTable.existingColumnNamed(\"note\").renameTo(<new>);",
				"// Either way, delete this line.");
	}

	@Test
	void changesWhetherAColumnAllowsNull() throws Exception {
		edit(ORDER, "{columnName = note; name = note;", "{allowsNull = Y; columnName = note; name = note;");
		editEarlier(ORDER, "allowsNull = N; \n            columnName = placed; ", "allowsNull = Y; \n            columnName = placed; ");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.existingColumnNamed(\"note\").setAllowsNull(ALLOWS_NULL);",
				"// TODO eogen: The rows of shop_order where placed is null need a value before it can be made not to",
				"// allow null. Set it, or delete this line if there are none.",
				"EOGEN_GAP;",
				"orderTable.existingColumnNamed(\"placed\").setAllowsNull(NOT_NULL);");
		assertCompilesButAtGaps(result);
	}

	@Test
	void changesAColumnsWidthPrecisionAndScale() throws Exception {
		edit(ORDER, "name = currencyCode; \n", "name = currencyCode; \n            width = 3; \n");
		edit(ORDER, "{allowsNull = N; columnName = total; name = total; prototypeName = amount; }", "{allowsNull = N; columnName = total; name = total; precision = 14; prototypeName = amount; scale = 4; }");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.existingColumnNamed(\"currency_code\").setWidthType(Types.VARCHAR, 3, null);",
				"orderTable.existingColumnNamed(\"total\").setNumericType(Types.DECIMAL, 4, 14, null);");
		assertThat(read(result)).contains("import java.sql.Types;");
		assertCompilesButAtGaps(result);
	}

	@Test
	void leavesAGapForAColumnWhoseTypeChanges() throws Exception {
		edit("Shop.eomodeld/Product.plist", "            prototypeName = intNumber; \n", "            prototypeName = varchar100; \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTable = database.existingTableNamed(\"product\");",
				"// TODO eogen: category in product changes from newIntegerColumn to newStringColumn(100). Change it,",
				"// such as with",
				"// productTable.existingColumnNamed(\"category\").setDataType(Types.VARCHAR, 0, 0, 100, null),",
				"// converting its values if need be, then delete this line.",
				"EOGEN_GAP;");
		assertCompilesButAtGaps(result);
	}

	@Test
	void leavesAGapForAColumnWhoseTypeHasNoCall() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = gid; externalType = uuid; name = gid; valueClassName = NSString; }, \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: eogen can't tell which column to make for Order.gid, whose class is String and external",
				"// type uuid. Add gid, then delete this line.",
				"EOGEN_GAP;");
		assertCompilesButAtGaps(result);
	}

	/**
	 * The external type says what a column with no call is, and the class only
	 * how the application reads it, as when {@code javax.json} becomes
	 * {@code jakarta.json}.
	 */
	@Test
	void writesNothingWhenOnlyTheClassOfAColumnWithNoCallChanges() throws Exception {
		addMetadata();
		edit(ORDER, "valueClassName = \"javax.json.JsonObject\";", "valueClassName = \"jakarta.json.JsonObject\";");
		MigrationResult check = fixture.generator().generateMigrations(options(), false);
		assertThat(check.getFindings()).isEmpty();
		assertThat(check.getMissing()).isEmpty();
		assertThat(generate().getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
		assertThat(fixture.resolve("src/main/java/com/example/shop/migrations/Shop1.java")).doesNotExist();
	}

	@Test
	void leavesAGapNamingBothExternalTypesWhenAColumnWithNoCallChangesType() throws Exception {
		addMetadata();
		edit(ORDER, "externalType = jsonb;", "externalType = json;");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: metadata in shop_order changes from a column for javax.json.JsonObject with external",
				"// type jsonb to a column for javax.json.JsonObject with external type json. Change it, converting its",
				"// values if need be, then delete this line.",
				"EOGEN_GAP;");
		assertThat(created(result).getChanges()).containsExactly("Changes the type of metadata in shop_order.");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Without an external type, the class is all that eogen has to go on.
	 */
	@Test
	void leavesAGapWhenTheClassOfAColumnWithNoCallOrExternalTypeChanges() throws Exception {
		String attribute = "        {allowsNull = Y; columnName = discount; name = discount; valueClassName = \"com.example.Money\"; }, \n";
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + attribute.replace("Money", "Price"));
		editEarlier(ORDER, ATTRIBUTES, ATTRIBUTES + attribute);
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: discount in shop_order changes from a column for com.example.Money to a column for",
				"// com.example.Price. Change it, converting its values if need be, then delete this line.",
				"EOGEN_GAP;");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Both classes make {@code newTimestampColumn}.
	 */
	@Test
	void writesNothingWhenATimestampBecomesAnOffsetDateTime() throws Exception {
		edit(ORDER, "prototypeName = dateTime; \n", "prototypeName = dateTime; \n            valueClassName = \"java.time.OffsetDateTime\"; \n");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
	}

	@Test
	void createsANewTableWithItsForeignKeysAndIndexes() throws Exception {
		addShipment(fixture.resolve("src/main/resources"));
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable shipmentTable = database.newTableNamed(\"shipment\");",
				"shipmentTable.newStringColumn(\"carrier\", 100, ALLOWS_NULL);",
				"shipmentTable.newIntegerColumn(\"id\", NOT_NULL);",
				"shipmentTable.newIntegerColumn(\"order_id\", NOT_NULL);",
				"shipmentTable.newTimestampColumn(\"shipped_at\", NOT_NULL);",
				"shipmentTable.create();",
				"shipmentTable.setPrimaryKey(\"id\");",
				"shipmentTable.addIndex(\"shipment_order\", new ColumnIndex(\"order_id\"), new ColumnIndex(\"shipped_at\"));",
				"",
				"shipmentTable.addForeignKey(\"order_id\", \"shop_order\", \"id\");");
		assertThat(read(result)).contains("import er.extensions.jdbc.ERXSQLHelper.ColumnIndex;");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Wonder's drop leaves the table's primary key support, which
	 * {@code setPrimaryKey} made: on PostgreSQL, its sequence.
	 */
	@Test
	void dropsARemovedTableAndThenItsPrimaryKeySupport() throws Exception {
		addShipment(earlier);
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable shipmentTable = database.existingTableNamed(\"shipment\");",
				"shipmentTable.drop();",
				"dropPrimaryKeySupport(database, shipmentTable, \"id\");");
		assertThat(read(result)).contains(
				"\t}\n\n\t/**\n\t * Drops what the primary key of a dropped table needed, such as its sequence on PostgreSQL, which the\n",
				"\tprivate static void dropPrimaryKeySupport(ERXMigrationDatabase database, ERXMigrationTable table, String... primaryKey) throws SQLException {\n",
				"executeAllOrNone(database, database.synchronizationFactory().dropPrimaryKeySupportStatementsForEntityGroup(primaryKeyEntityGroup(table, table.name(), columns)));",
				"\tprivate static NSArray<EOEntity> primaryKeyEntityGroup(ERXMigrationTable table, String name, NSArray<ERXMigrationColumn> primaryKey) {\n",
				"\tprivate static boolean executeAllOrNone(ERXMigrationDatabase database, NSArray<EOSQLExpression> expressions) throws SQLException {\n",
				"import java.sql.Connection;\nimport java.sql.SQLException;\nimport java.sql.Savepoint;\n").doesNotContain(" movePrimaryKeySupport(", "import java.sql.Types;")
				.endsWith("\t\t\t}\n\t\t\treturn false;\n\t\t}\n\t}\n}\n");
		assertThat(created(result).getChanges()).containsExactly("Drops shipment.");
		assertThat(created(result).getDropped()).containsExactly("shipment");
		assertThat(result.describeKeeping()).isEqualTo("To keep a table or a column that a model no longer maps, such as Shop's shipment, list it in the model's userInfo under eogen.keep.");
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("shipment").sequence("shipment_seq").nextval("shipment.id", "shipment_seq").table("shop_order").sequence("shop_order_seq")
				.nextval("shop_order.id", "shop_order_seq");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shop_order");
		assertThat(database.getSequences()).containsExactly("shop_order_seq");
		assertThat(database.getDefaults()).containsOnlyKeys("shop_order.id");
	}

	/**
	 * PostgreSQL's plugin makes no sequence for a primary key of two columns,
	 * but its statement drops one all the same, and fails.
	 */
	@Test
	void dropsAJoinTableWhosePrimaryKeyHasNoSupport() throws Exception {
		addShipmentItem(earlier);
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable shipmentItemTable = database.existingTableNamed(\"shipment_item\");",
				"shipmentItemTable.drop();",
				"dropPrimaryKeySupport(database, shipmentItemTable, \"item_id\", \"shipment_id\");");
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("shipment_item");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).isEmpty();
	}

	/**
	 * The table was made by hand, or its sequence has gone already.
	 */
	@Test
	void dropsATableWhoseDatabaseLacksItsSequence() throws Exception {
		addShipment(earlier);
		MigrationResult result = generate();
		FakeDatabase database = new FakeDatabase().table("shipment");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).isEmpty();
		assertThat(database.getSequences()).isEmpty();
	}

	/**
	 * Without the savepoint, the statement that fails would fail the rest of
	 * the migration's transaction, as the fake database has it.
	 */
	@Test
	void theFakeDatabaseFailsATransactionAsPostgresDoes() throws Exception {
		FakeDatabase database = new FakeDatabase().table("shipment");
		Connection connection = database.getConnection();
		try (java.sql.Statement statement = connection.createStatement()) {
			assertThatThrownBy(() -> statement.executeUpdate("DROP SEQUENCE shipment_seq CASCADE")).hasMessageContaining("sequence \"shipment_seq\" does not exist");
			assertThatThrownBy(() -> statement.executeUpdate("DROP TABLE shipment CASCADE")).hasMessageContaining("current transaction is aborted");
		}
		assertThatThrownBy(database::commit).hasMessageContaining("current transaction is aborted");
	}

	/**
	 * H2 ends the transaction with each such statement, and the savepoint with
	 * it, so that rolling back to it fails once the statement has. Its own
	 * plugin's statements don't reach a migration, but another's could.
	 */
	@Test
	void dropsATableWhoseDatabaseEndsTheTransactionWithEachStatement() throws Exception {
		addShipment(earlier);
		MigrationResult result = generate();
		FakeDatabase database = new FakeDatabase().endingTheTransactionWithEachStatement().table("shipment");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).isEmpty();
	}

	/**
	 * A plugin with no statements for primary key support returns null for
	 * them, which Wonder's own {@code dropPrimaryKey} fails on.
	 */
	@Test
	void dropsATableWhoseDatabaseNeedsNoPrimaryKeySupport() throws Exception {
		addShipment(earlier);
		MigrationResult result = generate();
		FakeDatabase database = new FakeDatabase().table("shipment");
		run(created(result), database, NO_PLUGIN);
		assertThat(database.getTables()).isEmpty();
	}

	/**
	 * A migration creates shipment, the next drops it, and a third creates it
	 * again: the first again, here. With the sequence left behind, its
	 * {@code setPrimaryKey} would fail.
	 */
	@Test
	void createsATableAgainUnderTheNameOfADroppedOne() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		addShipment(resources);
		ModelMigration creation = created(generate());
		assertThat(creation.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		addShipment(earlier);
		removeShipment(resources);
		ModelMigration drop = created(generate());
		assertThat(drop.getClassName()).isEqualTo("com.example.shop.migrations.Shop2");

		FakeDatabase database = new FakeDatabase().table("shop_order").sequence("shop_order_seq");
		run(creation, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shipment", "shop_order");
		assertThat(database.getSequences()).containsExactly("shipment_seq", "shop_order_seq");
		run(drop, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shop_order");
		assertThat(database.getSequences()).containsExactly("shop_order_seq");
		run(creation, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shipment", "shop_order");
		assertThat(database.getSequences()).containsExactly("shipment_seq", "shop_order_seq");
	}

	/**
	 * The gap offers the calls that a rename would be, which are for the lines
	 * that create the new table, and have its variable, and the migration has
	 * the methods that they call.
	 */
	@Test
	void asksWhetherATableDroppedWhileAnotherIsCreatedIsRenamed() throws Exception {
		addShipment(earlier);
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "consignment");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable consignmentTable = database.newTableNamed(\"consignment\");",
				"consignmentTable.newIntegerColumn(\"id\", NOT_NULL);",
				"consignmentTable.create();",
				"consignmentTable.setPrimaryKey(\"id\");",
				"",
				"// TODO eogen: Is consignment, a new table, shipment renamed? Then delete the lines that drop",
				"// shipment, and those that drop or add a foreign key, from it or to it, that stays, change its",
				"// columns, and replace the lines that create consignment with these calls:",
				"// ERXMigrationTable consignmentTable = database.existingTableNamed(\"shipment\");",
				"// renameTable(database, consignmentTable, \"consignment\");",
				"// renamePrimaryKeyConstraint(database, consignmentTable, \"shipment\", \"id\");",
				"// movePrimaryKeySupport(database, consignmentTable, \"shipment\", \"id\", Types.INTEGER);",
				"// renameForeignKey(database, consignmentTable, \"shipment\", new String[] { \"order_id\" }, new String[] { \"order_id\" }, \"shop_order\", new String[] { \"id\" }, \"id\");",
				"// Either way, delete this line, and any method that nothing calls.",
				"EOGEN_GAP;",
				"ERXMigrationTable shipmentTable = database.existingTableNamed(\"shipment\");",
				"shipmentTable.drop();",
				"dropPrimaryKeySupport(database, shipmentTable, \"id\");");
		assertThat(result.getFindings()).extracting(Finding::getCode, Finding::getObject).containsExactly(tuple(Finding.MIGRATION_GAP, "table shipment"));
		assertCompilesButAtGaps(result);
	}

	/**
	 * Once the gap is filled in, the migration compiles, and leaves what one
	 * that eogen wrote for a rename does, on each database: on PostgreSQL, the
	 * table's constraints, index and sequence, on H2 the foreign key's
	 * constraint, and on Derby, which renames neither that nor a table that a
	 * foreign key references, the foreign keys.
	 */
	@Test
	void renamesATableAsEogenWouldOnceTheGapIsFilledIn() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		addShipment(earlier);
		addModelEntity(resources, "Consignment", "consignment");
		ModelMigration filled = fillIn(generate(), "consignmentTable", "shipmentTable");
		removeModelEntity(resources, "Consignment");
		addShipment(resources);
		edit("Shop.eomodeld/Shipment.plist", "externalName = shipment;", "externalName = consignment;");
		ModelMigration renamed = created(generate());
		assertThat(renamed.getChanges()).containsExactly("Renames shipment to consignment.");
		for (ModelMigration migration : Arrays.asList(renamed, filled)) {
			FakeDatabase postgresql = new FakeDatabase().table("shop_order").table("shipment").constraint("shipment_pk", "shipment").sequence("shipment_seq").nextval("shipment.id", "shipment_seq")
					.foreignKey("shipment_order_id_id_fk", "shipment").index("shipment_order_id_idx", "shipment");
			run(migration, postgresql, POSTGRESQL);
			assertThat(postgresql.getTables()).containsExactly("consignment", "shop_order");
			assertThat(postgresql.getConstraints()).containsExactly(entry("consignment_pk", "consignment"));
			assertThat(postgresql.getSequences()).containsExactly("consignment_seq");
			assertThat(postgresql.getDefaults()).containsExactly(entry("consignment.id", "consignment_seq"));
			assertThat(postgresql.getForeignKeys()).containsExactly("consignment consignment_order_id_id_fk");
			assertThat(postgresql.getIndexes()).containsExactly(entry("consignment_order_id_idx", "consignment"));
			for (FakeDatabase database : Arrays.asList(asOnH2(), asOnDerby())) {
				database.table("shop_order").table("shipment").foreignKey("shipment_order_id_id_FK", "shipment", "(order_id) REFERENCES shop_order (id)").table("note")
						.foreignKey("note_shipment_id_id_FK", "note", "(shipment_id) REFERENCES shipment (id)");
				run(migration, database, NO_PLUGIN);
				assertThat(database.getTables()).containsExactly("consignment", "note", "shop_order");
				assertThat(database.getForeignKeys()).containsExactly("consignment consignment_order_id_id_FK", "note note_shipment_id_id_FK");
				assertThat(database.getReferences().get("note note_shipment_id_id_FK")).startsWith("(shipment_id) REFERENCES consignment (id)");
			}
		}
	}

	/**
	 * An entity and its table are both renamed, and another table's foreign key
	 * references it, which the migration would drop and add. The gap says to
	 * take those lines out too, since the foreign key stays.
	 */
	@Test
	void asksWhetherATableThatAForeignKeyReferencesIsRenamed() throws Exception {
		Path model = fixture.resolve("src/main/resources/Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "{className = \"com.example.shop.Tag\"; name = Tag; }", "{className = \"com.example.shop.Label\"; name = Label; }");
		replace(model.resolve("Tag.plist"), "className = \"com.example.shop.Tag\";", "className = \"com.example.shop.Label\";");
		replace(model.resolve("Tag.plist"), "externalName = tag;", "externalName = label;");
		replace(model.resolve("Tag.plist"), "name = Tag;", "name = Label;");
		Files.move(model.resolve("Tag.plist"), model.resolve("Label.plist"));
		replace(model.resolve("ProductTag.plist"), "destination = Tag;", "destination = Label;");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTagTable = database.existingTableNamed(\"product_tag\");",
				"// TODO eogen: Wonder has no call to drop the foreign key from product_tag(tag_id) to tag(id). Drop it",
				"// with SQL, or delete this line if the database has none, or drops it with its column.",
				"EOGEN_GAP;",
				"",
				"ERXMigrationTable labelTable = database.newTableNamed(\"label\");",
				"labelTable.newIntegerColumn(\"id\", NOT_NULL);",
				"labelTable.newStringColumn(\"name\", 100, NOT_NULL);",
				"labelTable.create();",
				"labelTable.setPrimaryKey(\"id\");",
				"",
				"productTagTable.addForeignKey(\"tag_id\", \"label\", \"id\");",
				"",
				"// TODO eogen: Is label, a new table, tag renamed? Then delete the lines that drop tag, and those that",
				"// drop or add a foreign key, from it or to it, that stays, change its columns, and replace the lines",
				"// that create label with these calls:",
				"// ERXMigrationTable labelTable = database.existingTableNamed(\"tag\");",
				"// renameTable(database, labelTable, \"label\");",
				"// renamePrimaryKeyConstraint(database, labelTable, \"tag\", \"id\");",
				"// movePrimaryKeySupport(database, labelTable, \"tag\", \"id\", Types.INTEGER);",
				"// Either way, delete this line, and any method that nothing calls.",
				"EOGEN_GAP;",
				"ERXMigrationTable tagTable = database.existingTableNamed(\"tag\");",
				"tagTable.drop();",
				"dropPrimaryKeySupport(database, tagTable, \"id\");");
		assertCompilesButAtGaps(result);

		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)");
		run(fillIn(result, "labelTable", "tagTable", "productTagTable.addForeignKey"), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("label", "product", "product_tag");
		assertThat(database.getReferences()).containsExactly(entry("product_tag product_tag_tag_id_id_FK", "(tag_id) REFERENCES label (id) ON DELETE NO ACTION ON UPDATE NO ACTION"));
	}

	/**
	 * Of several new tables, the calls have a placeholder for the name of the
	 * one that it is, in no quotes, so that they don't compile without it, and
	 * the dropped table's own variable. Its foreign key to itself goes with it.
	 */
	@Test
	void asksWhichOfSeveralNewTablesADroppedOneIsRenamed() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		addShipment(earlier);
		editEarlier("Shop.eomodeld/Shipment.plist", "destination = Order;", "destination = Shipment;");
		addModelEntity(resources, "Consignment", "consignment");
		replace(resources.resolve("Shop.eomodeld/index.eomodeld"), "name = Consignment; }, \n", "name = Consignment; }, \n        {className = \"com.example.shop.Parcel\"; name = Parcel; }, \n");
		Path consignment = resources.resolve("Shop.eomodeld/Consignment.plist");
		Files.write(resources.resolve("Shop.eomodeld/Parcel.plist"),
				new String(Files.readAllBytes(consignment), StandardCharsets.UTF_8).replace("Consignment", "Parcel").replace("consignment", "parcel").getBytes(StandardCharsets.UTF_8));
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsSubsequence(
				"// TODO eogen: Is one of consignment, parcel, new tables, shipment renamed? Then delete the lines that",
				"// drop shipment, and those that drop or add a foreign key, from it or to it, that stays, change its",
				"// columns, and replace the lines that create it with these calls, with its new name for <new>:",
				"// ERXMigrationTable shipmentTable = database.existingTableNamed(\"shipment\");",
				"// renameTable(database, shipmentTable, <new>);",
				"// renamePrimaryKeyConstraint(database, shipmentTable, \"shipment\", \"id\");",
				"// movePrimaryKeySupport(database, shipmentTable, \"shipment\", \"id\", Types.INTEGER);",
				"// renameForeignKey(database, shipmentTable, \"shipment\", new String[] { \"order_id\" }, new String[] { \"order_id\" }, <new>, new String[] { \"id\" }, \"id\");",
				"// Either way, delete this line, and any method that nothing calls.");
		assertCompilesButAtGaps(result);

		// In a schema, one of them may be in another.
		editEarlier("Shop.eomodeld/Shipment.plist", "externalName = shipment;", "externalName = \"shop.shipment\";");
		replace(consignment, "externalName = consignment;", "externalName = \"shop.consignment\";");
		assertThat(String.join(" ", upgrade(generate())).replace(" // ", " ")).contains("with its new name for <new>. renameTable keeps it in its schema, so if it moves to another, replace that "
				+ "with renameTo, where the database's rename takes a schema, as MySQL's does, or on PostgreSQL with the SQL ALTER TABLE shop.shipment SET SCHEMA <schema> and ALTER TABLE "
				+ "<schema>.shipment RENAME TO <new>, and then shipmentTable._setName(<schema>.<new>): ERXMigrationTable ", "renameTable(database, shipmentTable, <new>);");
	}

	/**
	 * A join table has no sequence on PostgreSQL to move, which the method
	 * leaves as it is. Nothing references it, and it has no foreign key, so the
	 * gap has nothing to say of one.
	 */
	@Test
	void asksWhetherATableWithNoForeignKeysIsRenamed() throws Exception {
		addShipmentItem(earlier);
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "consignment");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsSubsequence(
				"// TODO eogen: Is consignment, a new table, shipment_item renamed? Then delete the lines that drop",
				"// shipment_item, change its columns, and replace the lines that create consignment with these calls:",
				"// ERXMigrationTable consignmentTable = database.existingTableNamed(\"shipment_item\");",
				"// renameTable(database, consignmentTable, \"consignment\");",
				"// renamePrimaryKeyConstraint(database, consignmentTable, \"shipment_item\", \"item_id\", \"shipment_id\");",
				"// movePrimaryKeySupport(database, consignmentTable, \"shipment_item\", \"item_id\", Types.INTEGER, \"shipment_id\", Types.INTEGER);",
				"// Either way, delete this line, and any method that nothing calls.");
		assertThat(read(result)).doesNotContain("renameForeignKey(");
	}

	/**
	 * In a schema, the calls have the names with it, and the methods that they
	 * call give the database the new one without it where it needs that.
	 */
	@Test
	void asksWhetherATableDroppedInASchemaWhileAnotherIsCreatedThereIsRenamed() throws Exception {
		addShipment(earlier);
		editEarlier("Shop.eomodeld/Shipment.plist", "externalName = shipment;", "externalName = \"shop.shipment\";");
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "\"shop.consignment\"");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsSubsequence(
				"// its columns, and replace the lines that create shop.consignment with these calls:",
				"// ERXMigrationTable consignmentTable = database.existingTableNamed(\"shop.shipment\");",
				"// renameTable(database, consignmentTable, \"shop.consignment\");",
				"// renamePrimaryKeyConstraint(database, consignmentTable, \"shop.shipment\", \"id\");",
				"// movePrimaryKeySupport(database, consignmentTable, \"shop.shipment\", \"id\", Types.INTEGER);",
				"// renameForeignKey(database, consignmentTable, \"shop.shipment\", new String[] { \"order_id\" }, new String[] { \"order_id\" }, \"shop_order\", new String[] { \"id\" }, \"id\");");

		FakeDatabase database = new FakeDatabase().table("shop_order").table("shop.shipment").constraint("shop.shipment_pk", "shop.shipment").sequence("shop.shipment_seq")
				.nextval("shop.shipment.id", "shop.shipment_seq").foreignKey("shipment_order_id_id_fk", "shop.shipment").index("shop.shipment_order_id_idx", "shop.shipment");
		run(fillIn(result, "consignmentTable", "shipmentTable"), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shop.consignment", "shop_order");
		assertThat(database.getConstraints()).containsExactly(entry("shop.consignment_pk", "shop.consignment"));
		assertThat(database.getSequences()).containsExactly("shop.consignment_seq");
		assertThat(database.getForeignKeys()).containsExactly("shop.consignment consignment_order_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("shop.consignment_order_id_idx", "shop.consignment"));
	}

	/**
	 * A new table in another schema moves there too, which renameTable doesn't
	 * do, so the calls have Wonder's renameTo, and the gap the SQL that
	 * PostgreSQL needs instead. The other calls are for either.
	 */
	@Test
	void asksWhetherATableDroppedInASchemaWhileAnotherIsCreatedInAnotherIsRenamed() throws Exception {
		addShipment(earlier);
		editEarlier("Shop.eomodeld/Shipment.plist", "externalName = shipment;", "externalName = \"shop.shipment\";");
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "\"stock.consignment\"");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsSubsequence(
				"// ERXMigrationTable consignmentTable = database.existingTableNamed(\"shop.shipment\");",
				"// consignmentTable.renameTo(\"stock.consignment\");",
				"// renamePrimaryKeyConstraint(database, consignmentTable, \"shop.shipment\", \"id\");");
		assertThat(String.join(" ", upgrade(result)).replace(" // ", " ")).contains("replace the lines that create stock.consignment with these calls. On PostgreSQL, whose rename takes a name "
				+ "without a schema, and keeps a table in its own, replace renameTo with the SQL ALTER TABLE shop.shipment SET SCHEMA stock and ALTER TABLE stock.shipment RENAME TO consignment, "
				+ "and then consignmentTable._setName(\"stock.consignment\"): ERXMigrationTable ");
		assertThat(read(result)).doesNotContain("renameTable(");
		assertCompilesButAtGaps(result);
	}

	/**
	 * A join table's gap has a call for each of its foreign keys.
	 */
	@Test
	void asksWhetherAJoinTableIsRenamedWithItsForeignKeys() throws Exception {
		addTagging(earlier, "Labelling", "labelling");
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "consignment");
		assertThat(upgrade(generate())).containsSubsequence(
				"// renameForeignKey(database, consignmentTable, \"labelling\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"// renameForeignKey(database, consignmentTable, \"labelling\", new String[] { \"tag_id\" }, new String[] { \"tag_id\" }, \"tag\", new String[] { \"id\" }, \"id\");",
				"// Either way, delete this line, and any method that nothing calls.");

		// A column that the same migration renames in a table that one references has its new name by then.
		edit("Shop.eomodeld/Product.plist", "columnName = id;", "columnName = \"product_key\";");
		assertThat(upgrade(generate())).containsSubsequence("productTable.existingColumnNamed(\"id\").renameTo(\"product_key\");",
				"// renameForeignKey(database, consignmentTable, \"labelling\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"product_key\");");
	}

	/**
	 * Of a table that the earlier version only kept, eogen knows no more than
	 * its name, so the calls have placeholders for its keys, in no quotes, so
	 * that they don't compile without them.
	 */
	@Test
	void asksWhetherAKeptTableIsRenamedWithItsKeysLeftOut() throws Exception {
		keep(earlier, "shipment");
		addModelEntity(fixture.resolve("src/main/resources"), "Consignment", "consignment");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsSubsequence(
				"// TODO eogen: Is consignment, a new table, shipment renamed? Then delete the lines that drop",
				"// shipment, and those that drop or add a foreign key, from it or to it, that stays, change its",
				"// columns, and replace the lines that create consignment with these calls. The earlier version only",
				"// kept shipment, so eogen can't tell its keys: put them in place of <key> and the rest, and leave out",
				"// the calls for any that it doesn't have:",
				"// ERXMigrationTable consignmentTable = database.existingTableNamed(\"shipment\");",
				"// renameTable(database, consignmentTable, \"consignment\");",
				"// renamePrimaryKeyConstraint(database, consignmentTable, \"shipment\", <key>);",
				"// movePrimaryKeySupport(database, consignmentTable, \"shipment\", <key>, Types.<type>);",
				"// renameForeignKey(database, consignmentTable, \"shipment\", new String[] { <column> }, new String[] { <column> }, <destination>, new String[] { <destination column> }, <destination column>);",
				"// Either way, delete this line, and any method that nothing calls.");
		assertCompilesButAtGaps(result);
	}

	/**
	 * A project's own template that was written before migrations had methods
	 * leaves a migration that doesn't compile.
	 */
	@Test
	void reportsATemplateThatLeavesOutTheMethodsThatAMigrationCalls() throws Exception {
		List<String> lines = templateWithoutMethods();
		addShipment(earlier);
		MigrationOptions options = options();
		options.setTemplate("src/main/templates/ShopMigration.java");
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.isWritten()).isFalse();
		assertThat(result.getFindings()).extracting(Finding::getSeverity, Finding::getCode, Finding::getMessage).containsExactly(tuple(Finding.Severity.ERROR, Finding.FAILURE,
				"src/main/java/com/example/shop/migrations/Shop1.java: its upgrade method calls dropPrimaryKeySupport, but the migration template src/main/templates/ShopMigration.java doesn't write "
						+ "$migration.methodLines, which has it."));

		lines.addAll(lines.size() - 1, Arrays.asList("#foreach ($line in $migration.methodLines)", "$line", "#end"));
		Files.write(fixture.resolve("src/main/templates/ShopMigration.java"), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
		result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertCompilesButAtGaps(result);
	}

	@Test
	void reportsATemplateThatLeavesOutTheMethodThatARenameCalls() throws Exception {
		templateWithoutMethods();
		renameTag(fixture.resolve("src/main/resources"));
		MigrationOptions options = options();
		options.setTemplate("src/main/templates/ShopMigration.java");
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.isWritten()).isFalse();
		assertThat(result.getFindings()).extracting(Finding::getMessage).containsExactly(
				"src/main/java/com/example/shop/migrations/Shop1.java: its upgrade method calls renameTable, but the migration template src/main/templates/ShopMigration.java doesn't write "
						+ "$migration.methodLines, which has it.");
	}

	/**
	 * A migration that calls none of the methods, though a gap offers a call to
	 * one, may not need it, so that template will do.
	 */
	@Test
	void takesATemplateThatLeavesOutAMethodThatOnlyAGapOffers() throws Exception {
		templateWithoutMethods();
		replaceProductID();
		MigrationOptions options = options();
		options.setTemplate("src/main/templates/ShopMigration.java");
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.isWritten()).isTrue();
		assertThat(read(result)).contains("// renameForeignKey(database, ").doesNotContain(" renameForeignKey(ERXMigrationDatabase ");
	}

	/**
	 * Writes a project's own migration template, as one written before
	 * migrations had methods would be, with no {@code $migration.methodLines}.
	 *
	 * @return its lines
	 */
	private List<String> templateWithoutMethods() throws IOException {
		Path template = fixture.resolve("src/main/templates/ShopMigration.java");
		List<String> lines = new ArrayList<>(Arrays.asList("package ${migration.packageName};", "", "#foreach ($line in $migration.importLines)", "$line", "#end", "",
				"public class ${migration.className} extends ERXMigrationDatabase.Migration {", "\t@Override",
				"\tpublic void downgrade(EOEditingContext editingContext, ERXMigrationDatabase database) throws Throwable {", "\t}", "", "\t@Override",
				"\tpublic void upgrade(EOEditingContext editingContext, ERXMigrationDatabase database) throws Throwable {", "#foreach ($line in $migration.upgradeLines)", "$line", "#end", "\t}",
				"}"));
		Files.createDirectories(template.getParent());
		Files.write(template, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
		return lines;
	}

	/**
	 * The earlier version has Shipment, whose table has a foreign key to the
	 * order's, and an index. The model deletes Shipment, but keeps its table.
	 */
	@Test
	void keepsATableThatTheModelNoLongerMaps() throws Exception {
		addShipment(earlier);
		keep(fixture.resolve("src/main/resources"), "shipment");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);

		// A later change gets a migration without the drop.
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newStringColumn(\"gift_message\", 100, ALLOWS_NULL);");
		assertThat(result.describeKeeping()).isNull();
	}

	/**
	 * The earlier version keeps shipment, and a column of the order's table,
	 * which the model now neither maps nor keeps, so they go.
	 */
	@Test
	void dropsWhatTheEarlierVersionKeptAndTheModelNoLongerKeeps() throws Exception {
		keep(earlier, "shipment", "shop_order.legacy_code");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.existingColumnNamed(\"legacy_code\").delete();",
				"",
				// Of a table that was only kept, eogen can't tell the primary key.
				"ERXMigrationTable shipmentTable = database.existingTableNamed(\"shipment\");",
				"shipmentTable.drop();",
				"dropPrimaryKeySupport(database, shipmentTable);");
		assertThat(created(result).getChanges()).containsExactly("Removes legacy_code from shop_order.", "Drops shipment.");
		assertThat(created(result).getDropped()).containsExactly("shop_order.legacy_code", "shipment");
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("shop_order").sequence("shop_order_seq").table("shipment").sequence("shipment_seq");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("shop_order");
		assertThat(database.getSequences()).containsExactly("shop_order_seq");
	}

	@Test
	void namesTheVariableOfATableWithNoEntityAfterTheTable() throws Exception {
		keep(earlier, "AUDIT_LOG", "legacy-2019", "order");
		assertThat(upgrade(generate())).contains("ERXMigrationTable auditLogTable = database.existingTableNamed(\"AUDIT_LOG\");",
				"ERXMigrationTable legacy2019Table = database.existingTableNamed(\"legacy-2019\");", "ERXMigrationTable orderTable = database.existingTableNamed(\"order\");");
	}

	/**
	 * The model keeps the order's note, and the earlier version's index of it
	 * stays with it.
	 */
	@Test
	void keepsAColumnThatTheModelNoLongerMaps() throws Exception {
		editEarlier(ORDER, "{columnName = note; name = note;", "{allowsNull = Y; columnName = note; name = note;");
		editEarlier(ORDER, "    externalName = \"shop_order\"; \n",
				"    entityIndexes = ({attributes = (note); constraint = none; indexType = clustered; name = \"order_note\"; order = asc; }); \n    externalName = \"shop_order\"; \n");
		edit(ORDER, "        {columnName = note; name = note; prototypeName = longText; }, \n", "");
		edit(ORDER, "lines, note, placed", "lines, placed");
		keep(fixture.resolve("src/main/resources"), "shop_order.note");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
	}

	/**
	 * Order.note maps a new column, but the model keeps the old one, so the
	 * new column is added rather than the old one renamed.
	 */
	@Test
	void keepsTheOldColumnOfAnAttributeThatMapsANewOne() throws Exception {
		editEarlier(ORDER, "{columnName = note; name = note;", "{allowsNull = Y; columnName = note; name = note;");
		edit(ORDER, "{columnName = note; name = note;", "{allowsNull = Y; columnName = remarks; name = note;");
		keep(fixture.resolve("src/main/resources"), "shop_order.note");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(created(result).getChanges()).containsExactly("Adds remarks to shop_order.");
		assertCompilesButAtGaps(result);
	}

	/**
	 * The earlier version keeps shipment and a column of the order's table,
	 * which the model maps again: they are there already.
	 */
	@Test
	void mapsAKeptTableAndColumnAgain() throws Exception {
		keep(earlier, "shipment", "shop_order.legacy_code");
		addShipment(fixture.resolve("src/main/resources"));
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"legacy_code\"; name = legacyCode; prototypeName = varchar100; }, \n");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
	}

	/**
	 * A kept column that doesn't allow null needs a value in each row that the
	 * application inserts, which it no longer gives it.
	 */
	@Test
	void leavesAGapForAKeptColumnThatDoesNotAllowNull() throws Exception {
		editEarlier(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = N; columnName = \"legacy_code\"; name = legacyCode; prototypeName = varchar100; }, \n");
		keep(fixture.resolve("src/main/resources"), "shop_order.legacy_code");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: Shop keeps legacy_code in shop_order, which doesn't allow null, so the application",
				"// can't insert a row into shop_order unless the column has a default. Let it allow null, as the next",
				"// line does, or give it a default instead. Either way, delete this line.",
				"EOGEN_GAP;",
				"orderTable.existingColumnNamed(\"legacy_code\").setAllowsNull(ALLOWS_NULL);");
		assertThat(result.getFindings()).extracting(Finding::getCode, Finding::getObject).containsExactly(tuple(Finding.MIGRATION_GAP, "column legacy_code"));
		assertThat(created(result).getChanges()).containsExactly("Lets legacy_code in shop_order be null, as Shop keeps it.");
		assertThat(created(result).getDropped()).isEmpty();
		assertCompilesButAtGaps(result);
	}

	/**
	 * The earlier version's order has two to-ones to Shipment. The model
	 * deletes Shipment and both, but keeps its table and one's column, and
	 * still maps the other's: both foreign keys stay, as does the kept table's
	 * own, to the order's.
	 */
	@Test
	void keepsTheForeignKeysOfAndIntoAKeptTable() throws Exception {
		addShipment(earlier);
		String lastShipment = "        {allowsNull = Y; columnName = \"last_shipment_id\"; name = lastShipmentID; prototypeName = id; }, \n";
		String returnShipment = "        {allowsNull = Y; columnName = \"return_shipment_id\"; name = returnShipmentID; prototypeName = id; }, \n";
		editEarlier(ORDER, ATTRIBUTES, ATTRIBUTES + lastShipment + returnShipment);
		editEarlier(ORDER, "    relationships = (\n", "    relationships = (\n"
				+ "        {destination = Shipment; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = lastShipmentID; }); name = lastShipment; }, \n"
				+ "        {destination = Shipment; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = returnShipmentID; }); name = returnShipment; }, \n");
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + returnShipment);
		keep(fixture.resolve("src/main/resources"), "shipment", "shop_order.last_shipment_id");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
	}

	@Test
	void warnsOfAKeptNameThatDoesNothing() throws Exception {
		keep(fixture.resolve("src/main/resources"), "tag", "shop_order.note", "shipmnt");
		MigrationResult result = generate();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.UNCHANGED);
		assertThat(result.getFindings()).extracting(Finding::getSeverity, Finding::getCode, Finding::getMessage).containsExactly(
				tuple(Finding.Severity.WARNING, Finding.UNUSED_KEEP, "Shop's eogen.keep names tag, but Tag still maps it, so it does nothing."),
				tuple(Finding.Severity.WARNING, Finding.UNUSED_KEEP, "Shop's eogen.keep names shop_order.note, but Order.note still maps it, so it does nothing."),
				tuple(Finding.Severity.WARNING, Finding.UNUSED_KEEP, "Shop's eogen.keep names shipmnt, but the earlier version of Shop neither maps nor keeps it, so it does nothing."));
	}

	/**
	 * Wonder renames the table alone, but PostgreSQL's plugin names the primary
	 * key constraint after the table, so the migration renames it, and looks
	 * for the sequence by the table's name, so the migration moves it, and the
	 * column's default with it. The key's column comes with its type, since
	 * the plugin makes a sequence only for a number.
	 */
	@Test
	void renamesTheTableOfAnEntityThatKeepsItsNameAndThenItsPrimaryKeyConstraintAndSupport() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		MigrationResult result = generate();
		// The join table's foreign key to it stays as it is.
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable tagTable = database.existingTableNamed(\"tag\");",
				"renameTable(database, tagTable, \"label\");",
				"renamePrimaryKeyConstraint(database, tagTable, \"tag\", \"id\");",
				"movePrimaryKeySupport(database, tagTable, \"tag\", \"id\", Types.INTEGER);");
		assertThat(created(result).getChanges()).containsExactly("Renames tag to label.");
		assertThat(read(result)).contains(
				"\t}\n\n\t/**\n\t * Renames the primary key constraint of a renamed table, where the database's plugin names it after the\n",
				"\tprivate static void renamePrimaryKeyConstraint(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, String... primaryKey) throws SQLException {\n",
				"\" RENAME CONSTRAINT \" + oldConstraint.group(2) + \" TO \" + newConstraint.group(2)",
				"\tprivate static Matcher primaryKeyConstraint(ERXMigrationDatabase database, NSArray<EOEntity> entityGroup) {\n",
				"\t}\n\n\t/**\n\t * Moves what the primary key of a renamed table needs, such as its sequence on PostgreSQL, from the\n",
				"\tprivate static void movePrimaryKeySupport(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, Object... primaryKey) throws SQLException {\n",
				"ERXMigrationColumn column = table._newColumn((String) primaryKey[i], (Integer) primaryKey[i + 1], 0, 0, 0, false, null, null, false);",
				"\tprivate static NSArray<EOEntity> primaryKeyEntityGroup(ERXMigrationTable table, String name, NSArray<ERXMigrationColumn> primaryKey) {\n",
				"\tprivate static boolean executeAllOrNone(ERXMigrationDatabase database, NSArray<EOSQLExpression> expressions) throws SQLException {\n",
				"import java.sql.Types;\n", "import java.util.regex.Matcher;\n", "import java.util.regex.Pattern;\n",
				"\tprivate static void renameTable(ERXMigrationDatabase database, ERXMigrationTable table, String newName) throws SQLException {\n",
				"\tprivate static boolean replaceForeignKeys(ERXMigrationDatabase database, String table, String constraint, String newName, NSArray<EOSQLExpression> rename) throws SQLException {\n",
				"import java.sql.DatabaseMetaData;\n").doesNotContain(" dropPrimaryKeySupport(", "renameForeignKey(", "EORelationship");
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("tag").constraint("tag_pk", "tag").sequence("tag_seq").nextval("tag.id", "tag_seq");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getConstraints()).containsExactly(entry("label_pk", "label"));
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"));
	}

	/**
	 * PostgreSQL's plugin makes no sequence for a primary key of two columns,
	 * but its statement drops one all the same, and fails.
	 */
	@Test
	void renamesAJoinTableWhosePrimaryKeyHasNoSupport() throws Exception {
		addShipmentItem(earlier);
		addShipmentItem(fixture.resolve("src/main/resources"));
		edit("Shop.eomodeld/ShipmentItem.plist", "externalName = \"shipment_item\";", "externalName = \"consignment_item\";");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable shipmentItemTable = database.existingTableNamed(\"shipment_item\");",
				"renameTable(database, shipmentItemTable, \"consignment_item\");",
				"renamePrimaryKeyConstraint(database, shipmentItemTable, \"shipment_item\", \"item_id\", \"shipment_id\");",
				"movePrimaryKeySupport(database, shipmentItemTable, \"shipment_item\", \"item_id\", Types.INTEGER, \"shipment_id\", Types.INTEGER);");
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("shipment_item").constraint("shipment_item_pk", "shipment_item");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("consignment_item");
		assertThat(database.getConstraints()).containsExactly(entry("consignment_item_pk", "consignment_item"));
		assertThat(database.getSequences()).isEmpty();
	}

	/**
	 * The table was made by hand, or its sequence has gone already: the
	 * plugin's statements make the new one all the same, as the plugin would
	 * once the application asked it for a key.
	 */
	@Test
	void renamesATableWhoseDatabaseLacksItsSequence() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		FakeDatabase database = new FakeDatabase().table("tag");
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"));
	}

	/**
	 * A table of the new name was dropped before migrations dropped its
	 * sequence, or the application made the sequence when it found none. The
	 * migration makes it again, set to the renamed table's largest key.
	 */
	@Test
	void renamesATableWhoseDatabaseHasTheNewSequenceAlready() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		FakeDatabase database = new FakeDatabase().table("tag").sequence("tag_seq").nextval("tag.id", "tag_seq").sequence("label_seq");
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"));
	}

	/**
	 * The constraint was renamed by hand, or the table made by hand with the
	 * new name's constraint: there is none of the old name to rename, and the
	 * rest of the migration runs.
	 */
	@Test
	void renamesATableWhoseConstraintHasTheNewNameAlready() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		FakeDatabase database = new FakeDatabase().table("tag").constraint("label_pk", "tag").sequence("tag_seq").nextval("tag.id", "tag_seq");
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getConstraints()).containsExactly(entry("label_pk", "label"));
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"));
	}

	/**
	 * WebObjects' own plugin names no primary key constraint, and needs no
	 * primary key support, so the table is renamed alone: a constraint of the
	 * old name, made some other way, keeps it.
	 */
	@Test
	void renamesATableWhoseDatabaseNeedsNoPrimaryKeySupport() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		FakeDatabase database = new FakeDatabase().table("tag").constraint("tag_pk", "tag");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getConstraints()).containsExactly(entry("tag_pk", "label"));
		assertThat(database.getSequences()).isEmpty();
	}

	/**
	 * A migration renames tag, and the next creates another table under its
	 * old name. The sequence and, on PostgreSQL, the primary key constraint,
	 * tag_pk, that Wonder's rename leaves under that name would be in the way
	 * of its {@code setPrimaryKey}, but no longer are.
	 */
	@Test
	void createsATableUnderTheOldNameOfARenamedOne() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		renameTag(resources);
		ModelMigration rename = created(generate());
		assertThat(rename.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		renameTag(earlier);
		addModelEntity(resources, "Badge", "tag");
		ModelMigration creation = created(generate());
		assertThat(creation.getClassName()).isEqualTo("com.example.shop.migrations.Shop2");
		assertThat(creation.getChanges()).containsExactly("Creates tag.");

		FakeDatabase database = new FakeDatabase().table("tag").constraint("tag_pk", "tag").sequence("tag_seq").nextval("tag.id", "tag_seq");
		run(rename, database, POSTGRESQL);
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getConstraints()).containsExactly(entry("label_pk", "label"));
		run(creation, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label", "tag");
		assertThat(database.getSequences()).containsExactly("label_seq", "tag_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"), entry("tag.id", "tag_seq"));
		assertThat(database.getConstraints()).containsExactly(entry("label_pk", "label"), entry("tag_pk", "tag"));
	}

	/**
	 * A migration that drops one table and renames another has the methods for
	 * each, and the methods that they call once.
	 */
	@Test
	void dropsOneTableAndRenamesAnother() throws Exception {
		addShipment(earlier);
		renameTag(fixture.resolve("src/main/resources"));
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable tagTable = database.existingTableNamed(\"tag\");",
				"renameTable(database, tagTable, \"label\");",
				"renamePrimaryKeyConstraint(database, tagTable, \"tag\", \"id\");",
				"movePrimaryKeySupport(database, tagTable, \"tag\", \"id\", Types.INTEGER);",
				"",
				"ERXMigrationTable shipmentTable = database.existingTableNamed(\"shipment\");",
				"shipmentTable.drop();",
				"dropPrimaryKeySupport(database, shipmentTable, \"id\");");
		String content = read(result);
		for (String method : Arrays.asList(" dropPrimaryKeySupport(ERXMigrationDatabase ", " renamePrimaryKeyConstraint(ERXMigrationDatabase ", " primaryKeyConstraint(ERXMigrationDatabase ",
				" movePrimaryKeySupport(ERXMigrationDatabase ", " primaryKeyEntityGroup(ERXMigrationTable ", " renameTable(ERXMigrationDatabase ", " replaceForeignKeys(ERXMigrationDatabase ",
				" executeAllOrNone(ERXMigrationDatabase ")) {
			assertThat(content.split(Pattern.quote(method), -1)).as(method).hasSize(2);
		}
		assertCompilesButAtGaps(result);

		FakeDatabase database = new FakeDatabase().table("shipment").constraint("shipment_pk", "shipment").sequence("shipment_seq").nextval("shipment.id", "shipment_seq").table("tag")
				.constraint("tag_pk", "tag").sequence("tag_seq").nextval("tag.id", "tag_seq");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("label");
		assertThat(database.getConstraints()).containsExactly(entry("label_pk", "label"));
		assertThat(database.getSequences()).containsExactly("label_seq");
		assertThat(database.getDefaults()).containsExactly(entry("label.id", "label_seq"));
	}
	/**
	 * PostgreSQL's plugin names the constraint of each foreign key of the join
	 * table after the table, and makes an index for it, named after the table
	 * too, which Wonder's rename leaves under the old names. The calls rename
	 * each to what the plugin would name it now.
	 */
	@Test
	void renamesATableAndThenTheConstraintsAndIndexesOfItsForeignKeys() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTagTable = database.existingTableNamed(\"product_tag\");",
				"renameTable(database, productTagTable, \"product_label\");",
				"renamePrimaryKeyConstraint(database, productTagTable, \"product_tag\", \"product_id\", \"tag_id\");",
				"movePrimaryKeySupport(database, productTagTable, \"product_tag\", \"product_id\", Types.INTEGER, \"tag_id\", Types.INTEGER);",
				"renameForeignKey(database, productTagTable, \"product_tag\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"renameForeignKey(database, productTagTable, \"product_tag\", new String[] { \"tag_id\" }, new String[] { \"tag_id\" }, \"tag\", new String[] { \"id\" }, \"id\");");
		assertThat(created(result).getChanges()).containsExactly("Renames product_tag to product_label.");
		String content = read(result);
		assertThat(content).contains(
				"\t}\n\n\t/**\n\t * Renames the constraint and the index that the database's plugin named for a foreign key after its\n",
				"\tprivate static void renameForeignKey(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, String[] oldColumns, String[] columns,\n",
				"\t\t\tString destinationTable, String[] oldDestinationColumns, String... destinationColumns) throws SQLException {\n",
				"\" RENAME CONSTRAINT \" + oldConstraint.group(2) + \" TO \" + newConstraint.group(2)",
				"\" RENAME TO \" + newIndex.group(1)",
				"\tprivate static Matcher foreignKeyStatement(ERXMigrationDatabase database, ERXMigrationTable table, String name, String[] columns, String destinationTable,\n",
				"import com.webobjects.eoaccess.EORelationship;\n");
		for (String method : Arrays.asList(" renameForeignKey(ERXMigrationDatabase ", " foreignKeyStatement(ERXMigrationDatabase ", " primaryKeyEntityGroup(ERXMigrationTable ",
				" executeAllOrNone(ERXMigrationDatabase ")) {
			assertThat(content.split(Pattern.quote(method), -1)).as(method).hasSize(2);
		}
		assertCompilesButAtGaps(result);

		FakeDatabase database = productTags(new FakeDatabase());
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "product_label", "tag");
		assertThat(database.getConstraints()).containsExactly(entry("product_label_pk", "product_label"));
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_product_id_id_fk", "product_label product_label_tag_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("product_label_product_id_idx", "product_label"), entry("product_label_tag_id_idx", "product_label"));
	}

	/**
	 * A migration renames product_tag, and the next creates another table
	 * under its old name, with foreign keys from the same columns. The indexes
	 * that PostgreSQL's plugin made for the first table's foreign keys would
	 * have the names of the new table's, but no longer do.
	 */
	@Test
	void createsATableWithForeignKeysUnderTheOldNameOfARenamedOne() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		ModelMigration rename = created(generate());
		assertThat(rename.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		editEarlier("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		addTagging(resources, "Badge", "product_tag");
		MigrationResult result = generate();
		ModelMigration creation = created(result);
		assertThat(creation.getClassName()).isEqualTo("com.example.shop.migrations.Shop2");
		assertThat(creation.getChanges()).containsExactly("Creates product_tag.", "Adds a foreign key from product_tag(product_id) to product(id).",
				"Adds a foreign key from product_tag(tag_id) to tag(id).");

		FakeDatabase database = productTags(new FakeDatabase());
		run(rename, database, POSTGRESQL);
		run(creation, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "product_label", "product_tag", "tag");
		assertThat(database.getConstraints()).containsExactly(entry("product_label_pk", "product_label"), entry("product_tag_pk", "product_tag"));
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_product_id_id_fk", "product_label product_label_tag_id_id_fk",
				"product_tag product_tag_product_id_id_fk", "product_tag product_tag_tag_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("product_label_product_id_idx", "product_label"), entry("product_label_tag_id_idx", "product_label"),
				entry("product_tag_product_id_idx", "product_tag"), entry("product_tag_tag_id_idx", "product_tag"));
	}

	/**
	 * One foreign key's constraint and index were renamed by hand, and the
	 * other's are gone, or the table was made by hand without them: there is
	 * nothing of the old names to rename, and the rest of the migration runs.
	 */
	@Test
	void renamesATableWhoseForeignKeysHaveTheNewNamesAlreadyOrNone() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = new FakeDatabase().table("product").table("tag").table("product_tag").constraint("product_tag_pk", "product_tag")
				.foreignKey("product_label_product_id_id_fk", "product_tag").index("product_label_product_id_idx", "product_tag");
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "product_label", "tag");
		assertThat(database.getConstraints()).containsExactly(entry("product_label_pk", "product_label"));
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_product_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("product_label_product_id_idx", "product_label"));
	}

	/**
	 * WebObjects' own plugin, which H2's migrations get, makes no index for a
	 * foreign key, so an index of the old name, made some other way, keeps it.
	 * It names the constraint after the table, as PostgreSQL's does, but in
	 * capitals, and that is renamed: on H2, whose constraints' names are
	 * unique in a schema, the constraint would be in the way of a new table's
	 * under the old name.
	 */
	@Test
	void renamesATableWhoseDatabaseMakesNoIndexForAForeignKey() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = new FakeDatabase().table("product").table("tag").table("product_tag").foreignKey("product_tag_product_id_id_FK", "product_tag")
				.foreignKey("product_tag_tag_id_id_FK", "product_tag").index("product_tag_product_id_idx", "product_tag").index("product_tag_tag_id_idx", "product_tag");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", "product_label", "tag");
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_product_id_id_FK", "product_label product_label_tag_id_id_FK");
		assertThat(database.getIndexes()).containsExactly(entry("product_tag_product_id_idx", "product_label"), entry("product_tag_tag_id_idx", "product_label"));
	}

	/**
	 * On H2, whose migrations get WebObjects' own plugin, a constraint needs a
	 * name that is unique in its schema, so the constraints of a renamed
	 * table's foreign keys, which the plugin named after the table, would be
	 * in the way of a new table's under the old name, with foreign keys from
	 * the same columns, but no longer are.
	 */
	@Test
	void createsATableWithForeignKeysUnderTheOldNameOfARenamedOneWhereConstraintNamesAreUniqueInTheSchema() throws Exception {
		createsATableWithForeignKeysUnderTheOldNameOfARenamedOne("", asOnH2());
	}

	/**
	 * The same, of a table that is renamed in its schema.
	 */
	@Test
	void createsATableInASchemaWithForeignKeysUnderTheOldNameOfARenamedOneWhereConstraintNamesAreUniqueInTheSchema() throws Exception {
		createsATableWithForeignKeysUnderTheOldNameOfARenamedOne("shop.", asOnH2());
	}

	/**
	 * On Derby, which needs that too, but has no statement to rename a
	 * constraint, the migration drops each foreign key and adds it again.
	 */
	@Test
	void createsATableWithForeignKeysUnderTheOldNameOfARenamedOneWhereNoConstraintIsRenamed() throws Exception {
		createsATableWithForeignKeysUnderTheOldNameOfARenamedOne("", asOnDerby());
	}

	@Test
	void createsATableInASchemaWithForeignKeysUnderTheOldNameOfARenamedOneWhereNoConstraintIsRenamed() throws Exception {
		createsATableWithForeignKeysUnderTheOldNameOfARenamedOne("shop.", asOnDerby());
	}

	private void createsATableWithForeignKeysUnderTheOldNameOfARenamedOne(String schema, FakeDatabase database) throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		renameProductTag(schema + "product_tag", schema + "product_label");
		ModelMigration rename = created(generate());
		editEarlier("Shop.eomodeld/ProductTag.plist", "externalName = \"" + schema + "product_tag\";", "externalName = \"" + schema + "product_label\";");
		addTagging(resources, "Badge", schema + "product_tag");
		ModelMigration creation = created(generate());
		assertThat(creation.getChanges()).containsExactly("Creates " + schema + "product_tag.", "Adds a foreign key from " + schema + "product_tag(product_id) to product(id).",
				"Adds a foreign key from " + schema + "product_tag(tag_id) to tag(id).");

		database.table("product").table("tag").table(schema + "product_tag").foreignKey("product_tag_product_id_id_FK", schema + "product_tag", "(product_id) REFERENCES product (id)")
				.foreignKey("product_tag_tag_id_id_FK", schema + "product_tag", "(tag_id) REFERENCES tag (id)");
		run(rename, database, NO_PLUGIN);
		run(creation, database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", schema + "product_label", schema + "product_tag", "tag");
		assertThat(database.getForeignKeys()).containsExactly(schema + "product_label product_label_product_id_id_FK", schema + "product_label product_label_tag_id_id_FK",
				schema + "product_tag product_tag_product_id_id_FK", schema + "product_tag product_tag_tag_id_id_FK");
	}

	/**
	 * On H2 too, a foreign key's constraint that has the new name already, or
	 * that is gone, has nothing of the old name to rename, and the rest of
	 * the migration runs.
	 */
	@Test
	void renamesATableWhoseForeignKeysHaveTheNewNamesAlreadyOrNoneWhereConstraintNamesAreUniqueInTheSchema() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = asOnH2().table("product").table("tag").table("product_tag").foreignKey("product_label_product_id_id_FK", "product_tag");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", "product_label", "tag");
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_product_id_id_FK");
	}

	/**
	 * On Derby too: one foreign key has the new name already, and the other is
	 * there under both names, so that it can't be added under the new one, and
	 * the drop of the old one is undone.
	 */
	@Test
	void renamesATableWhoseForeignKeysHaveTheNewNamesAlreadyWhereNoConstraintIsRenamed() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").foreignKey("product_label_product_id_id_FK", "product_tag", "(product_id) REFERENCES product (id)")
				.foreignKey("product_label_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)").foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", "product_label", "tag");
		assertThat(database.getReferences()).containsExactly(entry("product_label product_label_product_id_id_FK", "(product_id) REFERENCES product (id)"),
				entry("product_label product_label_tag_id_id_FK", "(tag_id) REFERENCES tag (id)"), entry("product_label product_tag_tag_id_id_FK", "(tag_id) REFERENCES tag (id)"));
	}

	/**
	 * Derby renames no table that a foreign key references, so the migration
	 * drops those that do and adds them again, each as it was but for the
	 * table's name: the model's own, the table's to itself, and another
	 * model's, in another schema, which the model doesn't know of.
	 */
	@Test
	void renamesATableWithoutTheForeignKeysThatReferenceItWhereTheDatabaseNeedsThat() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").table("audit.entry")
				.foreignKey("product_tag_product_id_id_FK", "product_tag", "(product_id) REFERENCES product (id)")
				.foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id) ON DELETE CASCADE")
				.foreignKey("tag_parent_id_id_FK", "tag", "(parent_id) REFERENCES tag (id)")
				.foreignKey("entry_tag_id_id_FK", "audit.entry", "(tag_id, tag_name) REFERENCES tag (id, name) ON DELETE SET NULL ON UPDATE RESTRICT");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("audit.entry", "label", "product", "product_tag");
		assertThat(database.getReferences()).containsExactly(
				entry("audit.entry entry_tag_id_id_FK", "(tag_id, tag_name) REFERENCES label (id, name) ON DELETE SET NULL ON UPDATE RESTRICT"),
				entry("label tag_parent_id_id_FK", "(parent_id) REFERENCES label (id) ON DELETE NO ACTION ON UPDATE NO ACTION"),
				entry("product_tag product_tag_product_id_id_FK", "(product_id) REFERENCES product (id)"),
				entry("product_tag product_tag_tag_id_id_FK", "(tag_id) REFERENCES label (id) ON DELETE CASCADE ON UPDATE NO ACTION"));
	}

	/**
	 * No foreign key of the model references the join table, but another
	 * model's does, which the model doesn't know of.
	 */
	@Test
	void renamesATableThatOnlyAnotherModelsForeignKeyReferencesWhereTheDatabaseRefusesTo() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").table("note")
				.foreignKey("note_product_id_id_FK", "note", "(product_id, tag_id) REFERENCES product_tag (product_id, tag_id)");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("note", "product", "product_label", "tag");
		assertThat(database.getReferences())
				.containsExactly(entry("note note_product_id_id_FK", "(product_id, tag_id) REFERENCES product_label (product_id, tag_id) ON DELETE NO ACTION ON UPDATE NO ACTION"));
	}

	/**
	 * The database's metadata gives the foreign keys of a table in no schema
	 * with those of a table of its name in another, which aren't the table's,
	 * so the migration changes none: the rename fails as it would have.
	 */
	@Test
	void failsToRenameATableWhoseForeignKeysItCannotTellFromThoseOfAnotherSchemas() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		ModelMigration migration = created(generate());
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").table("shop.tag").table("shop.label").table("shop.entry")
				.foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)").foreignKey("entry_tag_id_id_FK", "shop.entry", "(tag_id) REFERENCES shop.tag (id)");
		Map<String, String> references = new TreeMap<>(database.getReferences());
		assertThatThrownBy(() -> run(migration, database, NO_PLUGIN))
				.hasRootCauseMessage("Operation 'RENAME' cannot be performed on object 'tag' because CONSTRAINT 'product_tag product_tag_tag_id_id_FK' is dependent on that object.");
		assertThat(database.getReferences()).isEqualTo(references);
	}

	/**
	 * Nor does it drop the foreign key of a table of the renamed one's name in
	 * another schema, where the renamed one's has the new name already.
	 */
	@Test
	void leavesTheForeignKeyOfATableOfTheSameNameInAnotherSchema() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").foreignKey("product_label_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)")
				.table("shop.product_label").foreignKey("product_tag_tag_id_id_FK", "shop.product_label", "(tag_id) REFERENCES tag (id)");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getForeignKeys()).containsExactly("product_label product_label_tag_id_id_FK", "shop.product_label product_tag_tag_id_id_FK");
	}

	/**
	 * In a schema, Derby takes neither the new name with the schema nor, with
	 * a foreign key to the table, the name alone.
	 */
	@Test
	void renamesATableInItsSchemaWithoutTheForeignKeysThatReferenceItWhereTheDatabaseNeedsThat() throws Exception {
		editEarlier("Shop.eomodeld/Tag.plist", "externalName = tag;", "externalName = \"shop.tag\";");
		edit("Shop.eomodeld/Tag.plist", "externalName = tag;", "externalName = \"shop.label\";");
		FakeDatabase database = asOnDerby().table("product").table("shop.tag").table("product_tag").foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES shop.tag (id)");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", "product_tag", "shop.label");
		assertThat(database.getReferences()).containsExactly(entry("product_tag product_tag_tag_id_id_FK", "(tag_id) REFERENCES shop.label (id) ON DELETE NO ACTION ON UPDATE NO ACTION"));
	}

	/**
	 * A migration renames a table and then, since the calls are in the order
	 * of the new names, the table that its foreign key references, which has
	 * its old name still when the foreign key gets its new one.
	 */
	@Test
	void renamesBothTablesOfAForeignKeyWhereTheDatabaseRenamesNeitherWithIt() throws Exception {
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"product_label\";");
		edit("Shop.eomodeld/Tag.plist", "externalName = tag;", "externalName = word;");
		MigrationResult result = generate();
		assertThat(upgrade(result)).filteredOn(line -> line.contains("rename") && !line.contains("Primary")).containsExactly(
				"renameTable(database, productTagTable, \"product_label\");",
				"renameForeignKey(database, productTagTable, \"product_tag\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"renameForeignKey(database, productTagTable, \"product_tag\", new String[] { \"tag_id\" }, new String[] { \"tag_id\" }, \"word\", new String[] { \"id\" }, \"id\");",
				"renameTable(database, tagTable, \"word\");");
		FakeDatabase database = asOnDerby().table("product").table("tag").table("product_tag").foreignKey("product_tag_product_id_id_FK", "product_tag", "(product_id) REFERENCES product (id)")
				.foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)");
		run(created(result), database, NO_PLUGIN);
		assertThat(database.getTables()).containsExactly("product", "product_label", "word");
		assertThat(database.getReferences()).containsExactly(
				entry("product_label product_label_product_id_id_FK", "(product_id) REFERENCES product (id) ON DELETE NO ACTION ON UPDATE NO ACTION"),
				entry("product_label product_label_tag_id_id_FK", "(tag_id) REFERENCES word (id) ON DELETE NO ACTION ON UPDATE NO ACTION"));
	}

	/**
	 * Where a statement ends the transaction, a foreign key that was dropped
	 * couldn't be brought back, and one that is deferrable couldn't be added
	 * as it was. So the migration fails there as it would have, and leaves the
	 * foreign key.
	 */
	@Test
	void failsToRenameATableWhoseForeignKeyItCouldLose() throws Exception {
		renameTag(fixture.resolve("src/main/resources"));
		ModelMigration migration = created(generate());
		FakeDatabase committing = asOnDerby().endingTheTransactionWithEachStatement();
		for (FakeDatabase database : Arrays.asList(committing.foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id)"),
				asOnDerby().foreignKey("product_tag_tag_id_id_FK", "product_tag", "(tag_id) REFERENCES tag (id) DEFERRABLE INITIALLY DEFERRED"))) {
			Map<String, String> references = new TreeMap<>(database.getReferences());
			database.table("product").table("tag").table("product_tag");
			assertThatThrownBy(() -> run(migration, database, NO_PLUGIN))
					.hasRootCauseMessage("Operation 'RENAME' cannot be performed on object 'tag' because CONSTRAINT 'product_tag product_tag_tag_id_id_FK' is dependent on that object.");
			assertThat(database.getTables()).containsExactly("product", "product_tag", "tag");
			assertThat(database.getReferences()).isEqualTo(references);
		}
	}

	/**
	 * A column of a foreign key is renamed with its table. Its constraint and
	 * index get the names that the plugin would give them now, after the new
	 * names of both, so that a foreign key from a new column with the old name
	 * can have its own.
	 */
	@Test
	void renamesAForeignKeyWhoseColumnIsRenamedWithItsTable() throws Exception {
		edit("Shop.eomodeld/OrderLine.plist", "externalName = \"order_line\";", "externalName = \"line_item\";");
		edit("Shop.eomodeld/OrderLine.plist", "columnName = \"product_id\";", "columnName = \"article_id\";");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderLineTable = database.existingTableNamed(\"order_line\");",
				"renameTable(database, orderLineTable, \"line_item\");",
				"renamePrimaryKeyConstraint(database, orderLineTable, \"order_line\", \"id\");",
				"movePrimaryKeySupport(database, orderLineTable, \"order_line\", \"id\", Types.INTEGER);",
				"orderLineTable.existingColumnNamed(\"product_id\").renameTo(\"article_id\");",
				"renameForeignKey(database, orderLineTable, \"order_line\", new String[] { \"order_id\" }, new String[] { \"order_id\" }, \"shop_order\", new String[] { \"id\" }, \"id\");",
				"renameForeignKey(database, orderLineTable, \"order_line\", new String[] { \"product_id\" }, new String[] { \"article_id\" }, \"product\", new String[] { \"id\" }, \"id\");");
		assertCompilesButAtGaps(result);

		FakeDatabase database = orderLines(new FakeDatabase());
		run(created(result), database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("line_item line_item_article_id_id_fk", "line_item line_item_order_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("line_item_article_id_idx", "line_item"), entry("line_item_order_id_idx", "line_item"));
	}

	/**
	 * An attribute keeps its name while its column's changes, in a table that
	 * keeps its own, and the column is a foreign key's. PostgreSQL's plugin
	 * named the foreign key's constraint and index after the column, which
	 * Wonder's rename leaves under the old names, so the call after it renames
	 * them to what the plugin would name them now.
	 */
	@Test
	void renamesAForeignKeysColumnAndThenItsConstraintAndIndex() throws Exception {
		edit(ORDER_LINE, "columnName = \"product_id\";", "columnName = \"article_id\";");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderLineTable = database.existingTableNamed(\"order_line\");",
				"orderLineTable.existingColumnNamed(\"product_id\").renameTo(\"article_id\");",
				"renameForeignKey(database, orderLineTable, \"order_line\", new String[] { \"product_id\" }, new String[] { \"article_id\" }, \"product\", new String[] { \"id\" }, \"id\");");
		assertThat(created(result).getChanges()).containsExactly("Renames product_id in order_line to article_id.");
		String content = read(result);
		for (String method : Arrays.asList(" renameForeignKey(ERXMigrationDatabase ", " foreignKeyStatement(ERXMigrationDatabase ", " executeAllOrNone(ERXMigrationDatabase ")) {
			assertThat(content.split(Pattern.quote(method), -1)).as(method).hasSize(2);
		}
		assertThat(content).doesNotContain(" primaryKeyEntityGroup(", " renameTable(");
		assertCompilesButAtGaps(result);

		FakeDatabase database = orderLines(new FakeDatabase());
		run(created(result), database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_article_id_id_fk", "order_line order_line_order_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("order_line_article_id_idx", "order_line"), entry("order_line_order_id_idx", "order_line"));
	}

	/**
	 * A migration renames a foreign key's column, and the next adds a column
	 * under its old name, with a foreign key to the same table, whose
	 * constraint and index the first column's would have been in the way of:
	 * on PostgreSQL, a constraint's name needs to be unique on its table.
	 */
	@Test
	void addsAForeignKeyFromANewColumnUnderTheOldNameOfARenamedOne() throws Exception {
		edit(ORDER_LINE, "columnName = \"product_id\";", "columnName = \"article_id\";");
		ModelMigration rename = created(generate());
		assertThat(rename.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		editEarlier(ORDER_LINE, "columnName = \"product_id\";", "columnName = \"article_id\";");
		edit(ORDER_LINE, "{allowsNull = N; columnName = quantity;",
				"{allowsNull = Y; columnName = \"product_id\"; name = formerProductID; prototypeName = id; }, \n        {allowsNull = N; columnName = quantity;");
		edit(ORDER_LINE, "            name = product; \n        }\n",
				"            name = product; \n        }, \n        {destination = Product; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = formerProductID; }); name = formerProduct; }\n");
		ModelMigration addition = created(generate());
		assertThat(addition.getClassName()).isEqualTo("com.example.shop.migrations.Shop2");
		assertThat(addition.getChanges()).containsExactly("Adds product_id to order_line.", "Adds a foreign key from order_line(product_id) to product(id).");

		FakeDatabase database = orderLines(new FakeDatabase());
		run(rename, database, POSTGRESQL);
		run(addition, database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_article_id_id_fk", "order_line order_line_order_id_id_fk", "order_line order_line_product_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("order_line_article_id_idx", "order_line"), entry("order_line_order_id_idx", "order_line"),
				entry("order_line_product_id_idx", "order_line"));
	}

	/**
	 * The foreign key's constraint was renamed by hand, and its index is gone,
	 * or the table was made by hand without it: there is nothing of the old
	 * names to rename, and the rest of the migration runs.
	 */
	@Test
	void renamesAForeignKeysColumnWhoseConstraintHasTheNewNameAlreadyAndIndexIsGone() throws Exception {
		edit(ORDER_LINE, "columnName = \"product_id\";", "columnName = \"article_id\";");
		edit(ORDER_LINE, "{allowsNull = N; columnName = price;", "{allowsNull = Y; columnName = price;");
		FakeDatabase database = new FakeDatabase().table("shop_order").table("product").table("order_line").foreignKey("order_line_article_id_id_fk", "order_line");
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_article_id_id_fk");
		assertThat(database.getIndexes()).isEmpty();
	}

	/**
	 * WebObjects' own plugin, which H2's migrations get, makes no index for a
	 * foreign key, but names its constraint after the column too, so that is
	 * renamed.
	 */
	@Test
	void renamesAForeignKeysColumnWhoseDatabaseMakesNoIndexForIt() throws Exception {
		edit(ORDER_LINE, "columnName = \"product_id\";", "columnName = \"article_id\";");
		FakeDatabase database = new FakeDatabase().table("shop_order").table("product").table("order_line").foreignKey("order_line_order_id_id_FK", "order_line")
				.foreignKey("order_line_product_id_id_FK", "order_line").index("order_line_product_id_idx", "order_line");
		run(created(generate()), database, NO_PLUGIN);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_article_id_id_FK", "order_line order_line_order_id_id_FK");
		assertThat(database.getIndexes()).containsExactly(entry("order_line_product_id_idx", "order_line"));
	}

	/**
	 * A foreign key's destination column is renamed. The plugin names the
	 * constraint after it too, but not the index, so only the constraint is
	 * renamed, in each table with a foreign key to it.
	 */
	@Test
	void renamesTheConstraintOfAForeignKeyWhoseDestinationColumnIsRenamed() throws Exception {
		edit(PRODUCT, "{allowsNull = N; columnName = id; name = id;", "{allowsNull = N; columnName = \"product_key\"; name = id;");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderLineTable = database.existingTableNamed(\"order_line\");",
				"renameForeignKey(database, orderLineTable, \"order_line\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"product_key\");",
				"",
				"ERXMigrationTable productTable = database.existingTableNamed(\"product\");",
				"productTable.existingColumnNamed(\"id\").renameTo(\"product_key\");",
				"",
				"ERXMigrationTable productTagTable = database.existingTableNamed(\"product_tag\");",
				"renameForeignKey(database, productTagTable, \"product_tag\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"product_key\");");
		assertThat(created(result).getChanges()).containsExactly("Renames id in product to product_key.");
		assertCompilesButAtGaps(result);

		FakeDatabase database = productTags(orderLines(new FakeDatabase()));
		run(created(result), database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_order_id_id_fk", "order_line order_line_product_id_product_key_fk", "product_tag product_tag_product_id_product_key_fk",
				"product_tag product_tag_tag_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("order_line_order_id_idx", "order_line"), entry("order_line_product_id_idx", "order_line"),
				entry("product_tag_product_id_idx", "product_tag"), entry("product_tag_tag_id_idx", "product_tag"));
	}

	/**
	 * A foreign key's column is dropped while another is added, which may be
	 * a rename, so the gap offers the calls that rename it and keep the foreign
	 * key, with its constraint and index, rather than add the same from the new
	 * column.
	 */
	@Test
	void asksWhetherAForeignKeysColumnDroppedWhileAnotherIsAddedIsRenamed() throws Exception {
		replaceProductID();
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderLineTable = database.existingTableNamed(\"order_line\");",
				"// TODO eogen: Wonder has no call to drop the foreign key from order_line(product_id) to product(id).",
				"// Drop it with SQL, or delete this line if the database has none, or drops it with its column.",
				"EOGEN_GAP;",
				"orderLineTable.newIntegerColumn(\"article_id\", ALLOWS_NULL);",
				"// TODO eogen: Is article_id, a new column in order_line, product_id renamed? Then replace the lines",
				"// that add article_id, delete product_id, and drop and add its foreign key with:",
				"// orderLineTable.existingColumnNamed(\"product_id\").renameTo(\"article_id\");",
				"// renameForeignKey(database, orderLineTable, \"order_line\", new String[] { \"product_id\" }, new String[] { \"article_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"// Either way, delete this line, and any method that nothing calls.",
				"EOGEN_GAP;",
				"orderLineTable.existingColumnNamed(\"product_id\").delete();",
				"",
				"orderLineTable.addForeignKey(\"article_id\", \"product\", \"id\");");
		assertThat(result.getFindings()).extracting(Finding::getObject).containsExactly("foreign key OrderLine.product", "column product_id");
		assertThat(read(result)).contains(" renameForeignKey(ERXMigrationDatabase ", " foreignKeyStatement(ERXMigrationDatabase ", " replaceForeignKeys(ERXMigrationDatabase ",
				" executeAllOrNone(ERXMigrationDatabase ").doesNotContain(" renameTable(ERXMigrationDatabase ", " primaryKeyEntityGroup(");
		assertCompilesButAtGaps(result);

		ModelMigration filled = fillIn(result, "newIntegerColumn(\"article_id\"", "existingColumnNamed(\"product_id\").delete()", "addForeignKey(\"article_id\"");
		FakeDatabase database = orderLines(new FakeDatabase());
		run(filled, database, POSTGRESQL);
		assertThat(database.getForeignKeys()).containsExactly("order_line order_line_article_id_id_fk", "order_line order_line_order_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("order_line_article_id_idx", "order_line"), entry("order_line_order_id_idx", "order_line"));
	}

	/**
	 * In a schema, the migration's own method finds the index, so the call only
	 * needs the table's name with the schema.
	 */
	@Test
	void asksWhetherAForeignKeysColumnDroppedInASchemaWhileAnotherIsAddedIsRenamed() throws Exception {
		editEarlier(ORDER_LINE, "externalName = \"order_line\";", "externalName = \"shop.order_line\";");
		edit(ORDER_LINE, "externalName = \"order_line\";", "externalName = \"shop.order_line\";");
		replaceProductID();
		assertThat(upgrade(generate())).containsSubsequence(
				"// orderLineTable.existingColumnNamed(\"product_id\").renameTo(\"article_id\");",
				"// renameForeignKey(database, orderLineTable, \"shop.order_line\", new String[] { \"product_id\" }, new String[] { \"article_id\" }, \"product\", new String[] { \"id\" }, \"id\");");
	}

	/**
	 * Wonder's renameTo gives PostgreSQL's plugin the new name with its schema,
	 * which PostgreSQL's rename doesn't take, so the migration's own method
	 * gives it the name alone once that fails, and the calls after it find the
	 * table under its new name, in its schema, where its constraint and indexes
	 * are too.
	 */
	@Test
	void renamesATableInItsSchemaAndThenWhatThePluginNamesAfterIt() throws Exception {
		renameProductTag("shop.product_tag", "shop.product_label");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTagTable = database.existingTableNamed(\"shop.product_tag\");",
				"renameTable(database, productTagTable, \"shop.product_label\");",
				"renamePrimaryKeyConstraint(database, productTagTable, \"shop.product_tag\", \"product_id\", \"tag_id\");",
				"movePrimaryKeySupport(database, productTagTable, \"shop.product_tag\", \"product_id\", Types.INTEGER, \"tag_id\", Types.INTEGER);",
				"renameForeignKey(database, productTagTable, \"shop.product_tag\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"renameForeignKey(database, productTagTable, \"shop.product_tag\", new String[] { \"tag_id\" }, new String[] { \"tag_id\" }, \"tag\", new String[] { \"id\" }, \"id\");");
		assertThat(created(result).getChanges()).containsExactly("Renames shop.product_tag to shop.product_label.");
		String content = read(result);
		assertThat(content).contains(
				"\t}\n\n\t/**\n\t * Renames a table in its schema, or in none, which Wonder's renameTo doesn't do on every database. It\n",
				"\tprivate static void renameTable(ERXMigrationDatabase database, ERXMigrationTable table, String newName) throws SQLException {\n",
				"\t\tif (!executeAllOrNone(database, table._renameToExpressions(newName)) && (name.equals(newName) || !executeAllOrNone(database, rename))\n",
				"ERXJDBCUtilities.executeUpdateScript(database.adaptorChannel(), ERXMigrationDatabase._stringsForExpressions(rename));\n",
				"\t\ttable._setName(newName);\n");
		for (String method : Arrays.asList(" renameTable(ERXMigrationDatabase ", " replaceForeignKeys(ERXMigrationDatabase ", " executeAllOrNone(ERXMigrationDatabase ")) {
			assertThat(content.split(Pattern.quote(method), -1)).as(method).hasSize(2);
		}
		assertCompilesButAtGaps(result);

		FakeDatabase database = productTags(new FakeDatabase(), "shop.");
		run(created(result), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "shop.product_label", "tag");
		assertThat(database.getConstraints()).containsExactly(entry("shop.product_label_pk", "shop.product_label"));
		assertThat(database.getForeignKeys()).containsExactly("shop.product_label product_label_product_id_id_fk", "shop.product_label product_label_tag_id_id_fk");
		assertThat(database.getIndexes()).containsExactly(entry("shop.product_label_product_id_idx", "shop.product_label"), entry("shop.product_label_tag_id_idx", "shop.product_label"));
	}

	/**
	 * A database whose rename takes the new name with its schema, as MySQL's
	 * does, gets it so, first: there the name alone would be a table in the
	 * current database.
	 */
	@Test
	void renamesATableInItsSchemaWhereTheDatabaseTakesTheSchema() throws Exception {
		renameProductTag("shop.product_tag", "shop.product_label");
		FakeDatabase database = productTags(new FakeDatabase(), "shop.").takingTheSchemaInARename();
		run(created(generate()), database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "shop.product_label", "tag");
	}

	/**
	 * Where the name alone fails too, as for a table that isn't there, the
	 * migration fails, as renameTo would.
	 */
	@Test
	void failsToRenameATableInASchemaThatIsNotThere() throws Exception {
		renameProductTag("shop.product_tag", "shop.product_label");
		ModelMigration migration = created(generate());
		assertThatThrownBy(() -> run(migration, new FakeDatabase().table("product").table("tag"), POSTGRESQL)).hasMessageContaining("rename to product_label")
				.hasRootCauseMessage("ERROR: relation \"shop.product_tag\" does not exist");
	}

	/**
	 * A migration renames shop.product_tag, and the next creates another table
	 * under its old name, in the same schema, with foreign keys from the same
	 * columns, which the first table's constraint and indexes would be in the
	 * way of.
	 */
	@Test
	void createsATableInASchemaUnderTheOldNameOfARenamedOne() throws Exception {
		Path resources = fixture.resolve("src/main/resources");
		renameProductTag("shop.product_tag", "shop.product_label");
		ModelMigration rename = created(generate());
		editEarlier("Shop.eomodeld/ProductTag.plist", "externalName = \"shop.product_tag\";", "externalName = \"shop.product_label\";");
		addTagging(resources, "Badge", "shop.product_tag");
		ModelMigration creation = created(generate());
		assertThat(creation.getChanges()).containsExactly("Creates shop.product_tag.", "Adds a foreign key from shop.product_tag(product_id) to product(id).",
				"Adds a foreign key from shop.product_tag(tag_id) to tag(id).");

		FakeDatabase database = productTags(new FakeDatabase(), "shop.");
		run(rename, database, POSTGRESQL);
		run(creation, database, POSTGRESQL);
		assertThat(database.getTables()).containsExactly("product", "shop.product_label", "shop.product_tag", "tag");
		assertThat(database.getConstraints()).containsExactly(entry("shop.product_label_pk", "shop.product_label"), entry("shop.product_tag_pk", "shop.product_tag"));
		assertThat(database.getIndexes()).containsExactly(entry("shop.product_label_product_id_idx", "shop.product_label"), entry("shop.product_label_tag_id_idx", "shop.product_label"),
				entry("shop.product_tag_product_id_idx", "shop.product_tag"), entry("shop.product_tag_tag_id_idx", "shop.product_tag"));
	}

	/**
	 * Wonder has no call that moves a table to another schema on PostgreSQL,
	 * so the migration leaves a gap that says how, before renameTo, which
	 * moves it where the database's rename takes a schema, and the calls that
	 * then find the table under its new name.
	 */
	@Test
	void asksForATableThatMovesToAnotherSchemaToBeMovedByHand() throws Exception {
		renameProductTag("shop.product_tag", "stock.product_label");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTagTable = database.existingTableNamed(\"shop.product_tag\");",
				"// TODO eogen: shop.product_tag moves to another schema, as stock.product_label, which Wonder's",
				"// renameTo doesn't do on PostgreSQL, whose rename takes a name without a schema, and keeps a table in",
				"// its own. The next line moves it where the database's rename takes a schema, as MySQL's does. On",
				"// PostgreSQL, run the SQL ALTER TABLE shop.product_tag SET SCHEMA stock and ALTER TABLE",
				"// stock.product_tag RENAME TO product_label instead, and then",
				"// productTagTable._setName(\"stock.product_label\"). Either way, delete this line.",
				"EOGEN_GAP;",
				"productTagTable.renameTo(\"stock.product_label\");",
				"renamePrimaryKeyConstraint(database, productTagTable, \"shop.product_tag\", \"product_id\", \"tag_id\");",
				"movePrimaryKeySupport(database, productTagTable, \"shop.product_tag\", \"product_id\", Types.INTEGER, \"tag_id\", Types.INTEGER);",
				"renameForeignKey(database, productTagTable, \"shop.product_tag\", new String[] { \"product_id\" }, new String[] { \"product_id\" }, \"product\", new String[] { \"id\" }, \"id\");",
				"renameForeignKey(database, productTagTable, \"shop.product_tag\", new String[] { \"tag_id\" }, new String[] { \"tag_id\" }, \"tag\", new String[] { \"id\" }, \"id\");");
		assertThat(result.getFindings()).extracting(Finding::getCode, Finding::getObject).containsExactly(tuple(Finding.MIGRATION_GAP, "table shop.product_tag"));
		assertThat(created(result).getChanges()).containsExactly("Renames shop.product_tag to stock.product_label.");
		assertThat(read(result)).doesNotContain("renameTable(");
		assertCompilesButAtGaps(result);
	}

	/**
	 * A table that moves into a schema, or out of one, into the one that the
	 * search path names first, which eogen can't tell, is moved by hand too.
	 */
	@Test
	void asksForATableThatMovesIntoASchemaToBeMovedByHand() throws Exception {
		renameProductTag("product_tag", "stock.product_tag");
		assertThat(String.join(" ", upgrade(generate())).replace(" // ", " ")).contains("TODO eogen: product_tag moves to another schema, as stock.product_tag, which "
				+ "Wonder's renameTo doesn't do on PostgreSQL, whose rename takes a name without a schema, and keeps a table in its own. The next line moves it where the "
				+ "database's rename takes a schema, as MySQL's does. On PostgreSQL, run the SQL ALTER TABLE product_tag SET SCHEMA stock instead, and then "
				+ "productTagTable._setName(\"stock.product_tag\"). Either way, delete this line. EOGEN_GAP;");
	}

	/**
	 * A table that moves out of a schema goes to the one that PostgreSQL's
	 * search path names first, which eogen can't tell.
	 */
	@Test
	void asksForATableThatMovesOutOfASchemaToBeMovedByHand() throws Exception {
		renameProductTag("shop.product_tag", "product_label");
		assertThat(String.join(" ", upgrade(generate())).replace(" // ", " ")).contains(
				"On PostgreSQL, run the SQL ALTER TABLE shop.product_tag SET SCHEMA <schema> and ALTER TABLE <schema>.product_tag RENAME TO product_label instead, and then "
						+ "productTagTable._setName(\"product_label\").");
	}


	@Test
	void addsTheForeignKeyOfANewToOneRelationshipOnceItsColumnExists() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"referrer_id\"; name = referrerID; prototypeName = id; }, \n");
		edit(ORDER, "    relationships = (\n", "    relationships = (\n        {destination = Party; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = referrerID; }); name = referrer; }, \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newIntegerColumn(\"referrer_id\", ALLOWS_NULL);",
				"",
				"orderTable.addForeignKey(\"referrer_id\", \"party\", \"id\");");
		assertCompilesButAtGaps(result);
	}

	@Test
	void leavesAGapForAForeignKeyThatWonderCannotDrop() throws Exception {
		editEarlier(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"referrer_id\"; name = referrerID; prototypeName = id; }, \n");
		editEarlier(ORDER, "    relationships = (\n", "    relationships = (\n        {destination = Party; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = referrerID; }); name = referrer; }, \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"// TODO eogen: Wonder has no call to drop the foreign key from shop_order(referrer_id) to party(id).",
				"// Drop it with SQL, or delete this line if the database has none, or drops it with its column.",
				"EOGEN_GAP;",
				"orderTable.existingColumnNamed(\"referrer_id\").delete();");
		assertThat(result.getFindings()).extracting(Finding::getObject).containsExactly("foreign key Order.referrer");
		assertCompilesButAtGaps(result);
	}

	@Test
	void addsIndexesAndLeavesAGapForOneThatIsDropped() throws Exception {
		String index = "    entityIndexes = ({attributes = (name); constraint = distinct; indexType = clustered; name = \"product_name\"; order = asc; }); \n";
		edit("Shop.eomodeld/Product.plist", "    externalName = product; \n", index + "    externalName = product; \n");
		editEarlier("Shop.eomodeld/Tag.plist", "    externalName = tag; \n", index.replace("product_name", "tag_name") + "    externalName = tag; \n");
		MigrationResult result = generate();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable productTable = database.existingTableNamed(\"product\");",
				"productTable.addUniqueIndex(\"product_name\", \"name\");",
				"",
				"ERXMigrationTable tagTable = database.existingTableNamed(\"tag\");",
				"// TODO eogen: Wonder has no call to drop the index tag_name from tag. Drop it with SQL, or delete",
				"// this line if the database has none.",
				"EOGEN_GAP;");
		assertCompilesButAtGaps(result);
	}

	@Test
	void addsASubentitysColumnToItsParentsTableAllowingNull() throws Exception {
		edit("Shop.eomodeld/Person.plist", ATTRIBUTES, ATTRIBUTES + "        {allowsNull = N; columnName = nickname; name = nickname; prototypeName = varchar100; }, \n");
		MigrationResult result = generate();
		assertThat(result.getFindings()).isEmpty();
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable partyTable = database.existingTableNamed(\"party\");",
				"partyTable.newStringColumn(\"nickname\", 100, ALLOWS_NULL);");
		assertCompilesButAtGaps(result);
	}

	@Test
	void writesTheFirstMigrationOfAModelThatHasNone() throws Exception {
		Files.delete(fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java"));
		MigrationOptions options = options();
		options.setModels(Collections.singletonList("Shop"));
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		ModelMigration migration = created(result);
		assertThat(migration.isFirst()).isTrue();
		// With no migration to follow, it goes in the package of the entity
		// classes.
		assertThat(migration.getClassName()).isEqualTo("com.example.shop.Shop0");
		assertThat(read(result)).isEqualTo(new String(Files.readAllBytes(expected().resolve("Shop0.java")), StandardCharsets.UTF_8));
		assertCompilesButAtGaps(result);
	}

	@Test
	void putsAModelsFirstMigrationBesideTheOtherModelsMigrations() throws Exception {
		Path notes = Files.createDirectories(fixture.resolve("src/main/resources/Notes.eomodeld"));
		Files.write(notes.resolve("index.eomodeld"), Arrays.asList("{", "    EOModelVersion = \"2.1\"; ", "    adaptorName = JDBC; ", "    connectionDictionary = {}; ",
				"    entities = ({className = \"com.example.notes.Note\"; name = Note; }); ", "}"));
		Files.write(notes.resolve("Note.plist"), Arrays.asList("{",
				"    attributes = ({allowsNull = N; columnName = id; name = id; prototypeName = id; }, {allowsNull = Y; columnName = text; name = text; prototypeName = longText; }); ",
				"    attributesUsedForLocking = (id); ", "    className = \"com.example.notes.Note\"; ", "    classProperties = (text); ", "    externalName = note; ", "    name = Note; ",
				"    primaryKeyAttributes = (id); ", "}"));
		MigrationOptions options = options();
		options.setModels(Arrays.asList("Notes", "Shop"));
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getMigrations()).extracting(ModelMigration::getModel, ModelMigration::getStatus, ModelMigration::getClassName)
				.containsExactly(tuple("Notes", Status.CREATED, "com.example.shop.migrations.Notes0"), tuple("Shop", Status.UNCHANGED, null));
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable noteTable = database.newTableNamed(\"note\");",
				"noteTable.newIntegerColumn(\"id\", NOT_NULL);",
				"noteTable.newLargeStringColumn(\"text\", ALLOWS_NULL);",
				"noteTable.create();",
				"noteTable.setPrimaryKey(\"id\");");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Shop's first migration needs Reference's currency table, but the
	 * Reference jar has no migrations, so the dependency is a gap, as
	 * {@code Shop0.java} shows. A jar with them gives the highest.
	 */
	@Test
	void dependsOnTheLatestMigrationOfAModelInADependency() throws Exception {
		Files.delete(fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java"));
		Path reference = temp.resolve("reference");
		Files.write(reference.resolve("Resources/Properties"), Collections.singletonList("Reference.MigrationClassPrefix=RefSchema"));
		Path sources = Files.createDirectories(temp.resolve("reference-sources/com/example/reference"));
		Files.write(sources.resolve("RefSchema3.java"), Arrays.asList("package com.example.reference;", "", "import com.webobjects.eocontrol.EOEditingContext;", "",
				"import er.extensions.migration.ERXMigrationDatabase;", "", "public class RefSchema3 extends ERXMigrationDatabase.Migration {",
				"\tpublic void downgrade(EOEditingContext editingContext, ERXMigrationDatabase database) {", "\t}", "",
				"\tpublic void upgrade(EOEditingContext editingContext, ERXMigrationDatabase database) {", "\t}", "}"));
		// Not a migration, though its name looks like one.
		Files.write(sources.resolve("RefSchema9.java"), Arrays.asList("package com.example.reference;", "", "public class RefSchema9 {", "}"));
		compile(reference, sources.resolve("RefSchema3.java"), sources.resolve("RefSchema9.java"));
		FixtureProject.jar(reference, temp.resolve("reference.jar"));
		MigrationOptions options = options();
		options.setModels(Collections.singletonList("Shop"));
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertThat(read(result)).contains("import com.webobjects.foundation.NSArray;", "import er.extensions.migration.ERXModelVersion;",
				"\t@Override\n\tpublic NSArray<ERXModelVersion> modelDependencies() {\n\t\treturn new NSArray<ERXModelVersion>(new ERXModelVersion(\"Reference\", 3));\n\t}\n");
		assertCompilesButAtGaps(result);
	}

	@Test
	void dependsOnTheLatestMigrationOfAnotherModelOfTheProject() throws Exception {
		addNotes(fixture.resolve("src/main/resources"));
		addNotes(earlier);
		Files.write(fixture.resolve("src/main/java/com/example/shop/migrations/Notes4.java"), Arrays.asList("package com.example.shop.migrations;", "", "public class Notes4 {", "}"));
		addMemo();
		MigrationResult result = generate();
		assertThat(result.getMigrations()).extracting(ModelMigration::getModel, ModelMigration::getStatus).containsExactly(tuple("Notes", Status.UNCHANGED), tuple("Shop", Status.CREATED));
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newIntegerColumn(\"memo_id\", ALLOWS_NULL);",
				"",
				"orderTable.addForeignKey(\"memo_id\", \"note\", \"id\");");
		assertThat(read(result)).contains("\t\treturn new NSArray<ERXModelVersion>(new ERXModelVersion(\"Notes\", 4));\n");
		assertCompilesButAtGaps(result);
	}

	/**
	 * Shop's first migration needs Notes's note table, and Reference's
	 * currency table, whose version is a gap.
	 */
	@Test
	void dependsOnEachModelWhoseTablesItNeeds() throws Exception {
		Files.delete(fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java"));
		addNotes(fixture.resolve("src/main/resources"));
		Files.write(fixture.resolve("src/main/java/com/example/shop/migrations/Notes4.java"), Arrays.asList("package com.example.shop.migrations;", "", "public class Notes4 {", "}"));
		addMemo();
		MigrationOptions options = options();
		options.setModels(Collections.singletonList("Shop"));
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).extracting(Finding::getCode, Finding::getObject).containsExactly(tuple(Finding.MIGRATION_GAP, "dependency on Reference"));
		assertThat(read(result)).contains("\t\treturn new NSArray<ERXModelVersion>(new ERXModelVersion[] {\n\t\t\t\tnew ERXModelVersion(\"Notes\", 4),\n"
				+ "\t\t\t\tnew ERXModelVersion(\"Reference\", EOGEN_GAP) });\n");
		assertThat(created(result).getGaps()).isEqualTo(1);
		assertCompilesButAtGaps(result);
	}

	@Test
	void dependsOnNoModelThatWonderDoesNotMigrate() throws Exception {
		Files.delete(fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java"));
		Files.write(fixture.resolve("src/main/resources/Properties"), Collections.singletonList("er.migration.skipModelNames=Reference"));
		MigrationOptions options = options();
		options.setModels(Collections.singletonList("Shop"));
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertThat(read(result)).doesNotContain("modelDependencies", "ERXModelVersion").contains("orderTable.addForeignKey(\"currency_code\", \"currency\", \"code\");");
	}

	@Test
	void writesNoFirstMigrationForAModelThatIsNotNamedAndHasNotChanged() throws Exception {
		Files.delete(fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java"));
		MigrationResult result = generate();
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus, ModelMigration::getReason).containsExactly(tuple(Status.UNCHANGED,
				"Its tables haven't changed since " + result.getSince() + ", and it has no migrations: name it to write its first, Shop0, which creates them."));
	}

	@Test
	void numbersAfterTheHighestMigrationAndAVendorSpecificOne() throws Exception {
		Path migrations = fixture.resolve("src/main/java/com/example/shop/migrations");
		Files.write(migrations.resolve("Shop1.java"), Arrays.asList("package com.example.shop.migrations;", "public class Shop1 {", "}"));
		Files.write(migrations.resolve("ShopPostgreSQL2.java"), Arrays.asList("package com.example.shop.migrations;", "public class ShopPostgreSQL2 extends ERXMigrationDatabase.Migration {", "}"));
		// Not a migration, though its name looks like one.
		Files.write(fixture.resolve("src/main/java/com/example/shop/ShopItem7.java"), Arrays.asList("package com.example.shop;", "public class ShopItem7 {", "}"));
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		assertThat(created(generate()).getClassName()).isEqualTo("com.example.shop.migrations.Shop3");
	}

	@Test
	void namesMigrationsAsTheProjectsPropertiesSay() throws Exception {
		Files.write(fixture.resolve("src/main/resources/Properties"), Arrays.asList("Shop.MigrationClassPrefix=com.example.migration.ShopMigration", "Shop.InitialMigrationVersion=4"));
		MigrationOptions options = options();
		options.setModels(Collections.singletonList("Shop"));
		ModelMigration migration = created(fixture.generator().generateMigrations(options, true));
		// Shop0 isn't one of its migrations, which ERXMigrator looks for as
		// com.example.migration.ShopMigration5 and on.
		assertThat(migration.getClassName()).isEqualTo("com.example.migration.ShopMigration5");
		assertThat(migration.isFirst()).isTrue();
		assertThat(migration.getFile()).isEqualTo(fixture.resolve("src/main/java/com/example/migration/ShopMigration5.java").toFile());
	}

	@Test
	void skipsAModelThatWonderDoesNotMigrate() throws Exception {
		Files.write(fixture.resolve("src/main/resources/Properties"), Collections.singletonList("er.migration.skipModelNames=Reference, Shop"));
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		assertThat(generate().getMigrations()).extracting(ModelMigration::getStatus, ModelMigration::getReason)
				.containsExactly(tuple(Status.SKIPPED, "er.migration.skipModelNames names it."));
	}

	@Test
	void putsMigrationsInTheGivenPackage() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		MigrationOptions options = options();
		options.setPackageName("com.example.db");
		assertThat(created(fixture.generator().generateMigrations(options, true)).getFile()).isEqualTo(fixture.resolve("src/main/java/com/example/db/Shop1.java").toFile());
	}

	@Test
	void writesNothingInADryRun() throws Exception {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = N; columnName = channel; name = channel; prototypeName = varchar100; }, \n");
		MigrationResult result = fixture.generator().generateMigrations(options(), false);
		assertThat(result.isWritten()).isFalse();
		assertThat(created(result).getFile()).doesNotExist();
		// The gap still has its line.
		assertThat(result.getFindings()).extracting(Finding::getLine).doesNotContainNull();
	}

	/**
	 * By default, a model with migrations is compared with the commit that
	 * added its latest, unless a later one changed it with the model, here the
	 * last commit, which has Shop0.
	 */
	@Test
	void comparesWithTheCommitOfTheLatestMigration() throws Exception {
		String commit = commit("Shop.");
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		MigrationOptions options = new MigrationOptions();
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getSince()).isEqualTo("each model's latest migration");
		assertThat(created(result).getSince()).isEqualTo("Shop0 (commit " + commit + ")");
		assertThat(upgrade(result)).containsExactly(
				"ERXMigrationTable orderTable = database.existingTableNamed(\"shop_order\");",
				"orderTable.newStringColumn(\"gift_message\", 100, ALLOWS_NULL);");
		assertThat(read(result)).contains(" * Changes the tables of the Shop model as it changed since Shop0 (commit " + commit + "):");

		options.setFrom("no-such-branch");
		Finding error = fixture.generator().generateMigrations(options, true).getFindings().get(0);
		assertThat(error.getCode()).isEqualTo(Finding.EARLIER_VERSION);
		assertThat(error.getMessage()).startsWith("no-such-branch is neither a folder nor a commit in ");
	}

	/**
	 * A model change committed with no migration, and then another commit,
	 * which a comparison with HEAD can't see.
	 */
	@Test
	void findsAModelChangeCommittedWithNoMigration() throws Exception {
		String shop0 = commit("Shop.");
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		commit("Gift messages.");
		Files.write(fixture.resolve("NOTES.txt"), Collections.singletonList("Something else."));
		commit("Something else.");
		MigrationOptions options = new MigrationOptions();
		MigrationResult check = fixture.generator().generateMigrations(options, false);
		assertThat(check.getMissing()).extracting(ModelMigration::describeMissing)
				.containsExactly("Shop changed since Shop0 (commit " + shop0 + "), with no migration: Adds gift_message to shop_order.");

		ModelMigration shop1 = created(fixture.generator().generateMigrations(options, true));
		assertThat(shop1.getClassName()).isEqualTo("com.example.shop.migrations.Shop1");
		// Until Shop1 is committed, eogen can't tell what has changed since it.
		check = fixture.generator().generateMigrations(options, false);
		assertThat(check.getMissing()).isEmpty();
		assertThat(check.getFindings()).extracting(Finding::getCode, Finding::getMessage)
				.containsExactly(tuple(Finding.NOT_COMPARED, "Shop's latest migration, Shop1, isn't committed yet, so eogen can't tell what changed since it."));

		String commit = commit("Shop1.");
		check = fixture.generator().generateMigrations(options, false);
		assertThat(check.getFindings()).isEmpty();
		assertThat(check.getMigrations()).extracting(ModelMigration::getStatus, ModelMigration::getReason)
				.containsExactly(tuple(Status.UNCHANGED, "Its tables haven't changed since Shop1 (commit " + commit + ")."));
	}

	/**
	 * A migration that isn't released yet may be edited with a change to its
	 * model, so the last commit that changed both is the one to compare with,
	 * and not one that changes only the migration, as a commit that tidies the
	 * Javadoc of every migration does.
	 */
	@Test
	void comparesWithTheLastCommitThatChangedTheLatestMigrationWithItsModel() throws Exception {
		commit("Shop.");
		Path shop0 = fixture.resolve("src/main/java/com/example/shop/migrations/Shop0.java");
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		Files.write(shop0, Collections.singletonList("// Adds gift_message to shop_order."), StandardOpenOption.APPEND);
		String both = commit("Gift messages, in Shop0.");
		Files.write(shop0, Collections.singletonList("// Tidied."), StandardOpenOption.APPEND);
		commit("Tidies Shop0.");
		MigrationOptions options = new MigrationOptions();
		MigrationResult check = fixture.generator().generateMigrations(options, false);
		assertThat(check.getFindings()).isEmpty();
		assertThat(check.getMigrations()).extracting(ModelMigration::getStatus, ModelMigration::getReason)
				.containsExactly(tuple(Status.UNCHANGED, "Its tables haven't changed since Shop0 (commit " + both + ")."));

		edit(ORDER, "{allowsNull = Y; columnName = \"gift_message\";", "{allowsNull = N; columnName = \"gift_message\";");
		commit("Gift messages are mandatory.");
		Files.write(shop0, Collections.singletonList("// Tidied again."), StandardOpenOption.APPEND);
		commit("Tidies Shop0 again.");
		check = fixture.generator().generateMigrations(options, false);
		assertThat(check.getMissing()).extracting(ModelMigration::describeMissing)
				.containsExactly("Shop changed since Shop0 (commit " + both + "), with no migration: Makes gift_message in shop_order not allow null.");
	}

	/**
	 * Shop0 and Notes0 came in different commits, and each model changed after
	 * its own. Notes0 is so like Shop0 that git takes it for a copy, which eogen
	 * mustn't follow back to Shop0's commit. Labels has no migrations, so it is
	 * compared with the last commit.
	 */
	@Test
	void comparesEachModelWithTheCommitOfItsOwnLatestMigration() throws Exception {
		String shop0 = commit("Shop.");
		addNotes(fixture.resolve("src/main/resources"));
		Files.write(fixture.resolve("src/main/java/com/example/shop/migrations/Notes0.java"), Arrays.asList("package com.example.shop.migrations;", "", "public class Notes0 {", "}"));
		String notes0 = commit("Notes.");
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		addModel(fixture.resolve("src/main/resources"), "Labels", "Label", "label", "");
		commit("Gift messages, and labels.");
		replace(fixture.resolve("src/main/resources/Notes.eomodeld/Note.plist"), "attributes = ({",
				"attributes = ({allowsNull = Y; columnName = body; name = body; prototypeName = longText; }, {");
		String last = commit("Note bodies.");
		MigrationResult result = fixture.generator().generateMigrations(new MigrationOptions(), false);
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getMigrations()).extracting(ModelMigration::getModel, ModelMigration::getStatus, ModelMigration::getSince).containsExactly(
				tuple("Labels", Status.UNCHANGED, "commit " + last),
				tuple("Notes", Status.CREATED, "Notes0 (commit " + notes0 + ")"),
				tuple("Shop", Status.CREATED, "Shop0 (commit " + shop0 + ")"));
		assertThat(result.getMissing()).extracting(ModelMigration::getModel, ModelMigration::getChanges).containsExactly(
				tuple("Notes", Collections.singletonList("Adds body to note.")),
				tuple("Shop", Collections.singletonList("Adds gift_message to shop_order.")));
	}

	@Test
	void reportsAModelWithMigrationsThatTheEarlierVersionLacks() throws Exception {
		Path empty = Files.createDirectories(temp.resolve("empty"));
		MigrationOptions options = options();
		options.setFrom(empty.toString());
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getMigrations()).extracting(ModelMigration::getStatus).containsExactly(Status.SKIPPED);
		assertThat(result.getFindings()).extracting(Finding::getSeverity, Finding::getCode, Finding::getMessage).containsExactly(tuple(Finding.Severity.WARNING, Finding.NOT_COMPARED,
				"Shop has migrations, but the models in " + empty.toString().replace(File.separatorChar, '/') + " has no Shop model, so eogen can't tell what changed."));
	}

	@Test
	void reportsAnEarlierVersionThatFailsToLoad() throws Exception {
		editEarlier(ORDER, "name = Order;", "name = Order");
		MigrationResult result = generate();
		assertThat(result.hasErrors()).isTrue();
		assertThat(result.getMigrations()).isEmpty();
		assertThat(result.getFindings().get(0).getMessage()).startsWith("In the models in ");
	}

	@Test
	void rendersAProjectsOwnTemplate() throws Exception {
		Path template = fixture.resolve("src/main/templates/ShopMigration.java");
		// With LF line endings, as .gitattributes checks out the bundled
		// templates, on Windows too.
		Files.write(template, (String.join("\n", "package ${migration.packageName};", "", "#foreach ($line in $migration.importLines([\"com.example.shop.Base\"]))", "$line", "#end", "",
				"public class ${migration.className} extends Base {", "\t@Override", "\tpublic void upgrade(EOEditingContext editingContext, ERXMigrationDatabase database) throws Throwable {",
				"#foreach ($line in $migration.upgradeLines)", "$line", "#end", "\t}", "", "\t// $migration.gapCount gaps, $migration.notAProperty", "}") + "\n").getBytes(StandardCharsets.UTF_8));
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"gift_message\"; name = giftMessage; prototypeName = varchar100; }, \n");
		MigrationOptions options = options();
		options.setTemplate("src/main/templates/ShopMigration.java");
		MigrationResult result = fixture.generator().generateMigrations(options, true);
		// An unresolved reference is an error, so nothing is written.
		assertThat(result.isWritten()).isFalse();
		assertThat(result.getFindings()).extracting(Finding::getCode).containsExactly(Finding.UNRESOLVED_REFERENCE);
		Files.write(template, new String(Files.readAllBytes(template), StandardCharsets.UTF_8).replace(", $migration.notAProperty", "").getBytes(StandardCharsets.UTF_8));
		result = fixture.generator().generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertThat(read(result)).contains("import com.example.shop.Base;\nimport com.webobjects.eocontrol.EOEditingContext;\n\nimport er.extensions.migration.ERXMigrationDatabase;",
				"public class Shop1 extends Base {", "\t// 0 gaps\n");
	}

	@Test
	void writesTheFirstMigrationsOfTheCorpusModels() throws Exception {
		Path project = temp.resolve("corpus");
		FixtureProject.copyTree(CorpusTest.corpus().resolve("project"), project);
		Path prototypes = temp.resolve("erprototypes.jar");
		FixtureProject.jar(CorpusTest.corpus().resolve("framework"), prototypes);
		EOGenerator generator = new EOGenerator(project.toFile(), Collections.singletonList(project.resolve("src/main/resources").toFile()), Collections.singletonList(prototypes.toFile()));
		MigrationOptions options = new MigrationOptions();
		options.setFrom(Files.createDirectories(temp.resolve("empty")).toString());
		options.setModels(Arrays.asList("BugTracker", "ERAttachment", "ERCoreBusinessLogic", "ERIndexing", "ERMail", "ERTaggable", "ERXPartialBase", "ERXPartialExample", "Ledger", "Movies",
				"Rentals"));
		MigrationResult result = generator.generateMigrations(options, true);
		assertThat(result.getFindings()).isEmpty();
		assertThat(result.getCreated()).hasSize(11);
		for (ModelMigration migration : result.getCreated()) {
			Path expected = CorpusTest.corpus().resolve("migrations/" + migration.getModel() + "0.java");
			assertThat(new String(Files.readAllBytes(migration.getFile().toPath()), StandardCharsets.UTF_8)).as(expected.toString())
					.isEqualTo(new String(Files.readAllBytes(expected), StandardCharsets.UTF_8));
		}
		assertCompilesButAtGaps(result);
	}

	/**
	 * Adds a Shipment entity, whose table has a foreign key to the order's and
	 * an index of two columns, to the Shop model in a folder.
	 */
	private static void addShipment(Path resources) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop.Tag\"; name = Tag; }\n",
				"        {className = \"com.example.shop.Shipment\"; name = Shipment; }, \n        {className = \"com.example.shop.Tag\"; name = Tag; }\n");
		Files.write(model.resolve("Shipment.plist"), Arrays.asList("{",
				"    attributes = (",
				"        {allowsNull = Y; columnName = carrier; name = carrier; prototypeName = varchar100; }, ",
				"        {allowsNull = N; columnName = id; name = id; prototypeName = id; }, ",
				"        {allowsNull = N; columnName = \"order_id\"; name = orderID; prototypeName = id; }, ",
				"        {allowsNull = N; columnName = \"shipped_at\"; name = shippedAt; prototypeName = dateTime; }",
				"    ); ",
				"    attributesUsedForLocking = (id, orderID); ",
				"    className = \"com.example.shop.Shipment\"; ",
				"    classProperties = (carrier, order, shippedAt); ",
				"    entityIndexes = ({attributes = (orderID, shippedAt); constraint = none; indexType = clustered; name = \"shipment_order\"; order = asc; }); ",
				"    externalName = shipment; ",
				"    name = Shipment; ",
				"    primaryKeyAttributes = (id); ",
				"    relationships = ({destination = Order; isMandatory = Y; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = orderID; }); name = order; }); ",
				"}"));
	}

	/**
	 * Takes the Shipment entity out of the Shop model in a folder again.
	 */
	private static void removeShipment(Path resources) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop.Shipment\"; name = Shipment; }, \n", "");
		Files.delete(model.resolve("Shipment.plist"));
	}

	/**
	 * Renames the table of the Shop model's Tag, in a folder, from tag to
	 * label.
	 */
	private static void renameTag(Path resources) throws IOException {
		replace(resources.resolve("Shop.eomodeld/Tag.plist"), "externalName = tag;", "externalName = label;");
	}

	/**
	 * Adds a ShipmentItem entity, whose table's primary key has two columns,
	 * as a join table's has, to the Shop model in a folder.
	 */
	private static void addShipmentItem(Path resources) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop.Tag\"; name = Tag; }\n",
				"        {className = EOGenericRecord; name = ShipmentItem; }, \n        {className = \"com.example.shop.Tag\"; name = Tag; }\n");
		Files.write(model.resolve("ShipmentItem.plist"), Arrays.asList("{",
				"    attributes = (",
				"        {allowsNull = N; columnName = \"item_id\"; name = itemID; prototypeName = id; }, ",
				"        {allowsNull = N; columnName = \"shipment_id\"; name = shipmentID; prototypeName = id; }",
				"    ); ",
				"    attributesUsedForLocking = (itemID, shipmentID); ",
				"    className = EOGenericRecord; ",
				"    externalName = \"shipment_item\"; ",
				"    name = ShipmentItem; ",
				"    primaryKeyAttributes = (itemID, shipmentID); ",
				"}"));
	}
	/**
	 * Adds an entity whose table joins products and tags, as ProductTag's
	 * does, with a foreign key to each, to the Shop model in a folder.
	 */
	private static void addTagging(Path resources, String entity, String table) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop.Tag\"; name = Tag; }\n",
				"        {className = EOGenericRecord; name = " + entity + "; }, \n        {className = \"com.example.shop.Tag\"; name = Tag; }\n");
		Files.write(model.resolve(entity + ".plist"), Arrays.asList("{",
				"    attributes = (",
				"        {allowsNull = N; columnName = \"product_id\"; name = productID; prototypeName = id; }, ",
				"        {allowsNull = N; columnName = \"tag_id\"; name = tagID; prototypeName = id; }",
				"    ); ",
				"    attributesUsedForLocking = (productID, tagID); ",
				"    className = EOGenericRecord; ",
				"    externalName = \"" + table + "\"; ",
				"    name = " + entity + "; ",
				"    primaryKeyAttributes = (productID, tagID); ",
				"    relationships = (",
				"        {destination = Product; isMandatory = Y; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = productID; }); name = product; }, ",
				"        {destination = Tag; isMandatory = Y; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = tagID; }); name = tag; }",
				"    ); ",
				"}"));
	}

	/**
	 * Gives a database the Shop model's product_tag, with its primary key
	 * constraint, and the constraints and indexes of its foreign keys, as
	 * PostgreSQL's plugin names them, and the tables that they reference.
	 */
	private static FakeDatabase productTags(FakeDatabase database) {
		return productTags(database, "");
	}

	/**
	 * Gives a database the Shop model's product_tag, in a schema, as
	 * {@link #productTags(FakeDatabase)} does.
	 *
	 * @param schema the schema with a full stop, or empty for none
	 */
	private static FakeDatabase productTags(FakeDatabase database, String schema) {
		String table = schema + "product_tag";
		return database.table("product").table("tag").table(table).constraint(table + "_pk", table).foreignKey("product_tag_product_id_id_fk", table)
				.foreignKey("product_tag_tag_id_id_fk", table).index(table + "_product_id_idx", table).index(table + "_tag_id_idx", table);
	}

	/**
	 * Returns a database that needs a constraint's name to be unique in its
	 * schema, and that ends the transaction with each statement, as H2 does.
	 * Its migrations get WebObjects' own plugin.
	 */
	private static FakeDatabase asOnH2() {
		return new FakeDatabase().needingConstraintNamesUniqueInTheSchema().endingTheTransactionWithEachStatement();
	}

	/**
	 * Returns a database that needs a constraint's name to be unique in its
	 * schema, and that renames neither a constraint nor a table that a foreign
	 * key references, as Derby does. Its plugin names a foreign key's
	 * constraint as WebObjects' own does.
	 */
	private static FakeDatabase asOnDerby() {
		return new FakeDatabase().needingConstraintNamesUniqueInTheSchema().renamingAsDerbyDoes();
	}

	/**
	 * Gives a database the Shop model's order_line, with its primary key's
	 * constraint and support, and the constraints and indexes of its foreign
	 * keys, as PostgreSQL's plugin names them, and the tables that they
	 * reference.
	 */
	private static FakeDatabase orderLines(FakeDatabase database) {
		return database.table("shop_order").table("product").table("order_line").constraint("order_line_pk", "order_line").sequence("order_line_seq")
				.nextval("order_line.id", "order_line_seq").foreignKey("order_line_order_id_id_fk", "order_line").foreignKey("order_line_product_id_id_fk", "order_line")
				.index("order_line_order_id_idx", "order_line").index("order_line_product_id_idx", "order_line");
	}

	/**
	 * Gives the Shop model's OrderLine a new attribute, articleID, for a new
	 * column, article_id, that allows null, in place of productID and its
	 * product_id, in its relationship to Product.
	 */
	private void replaceProductID() throws IOException {
		edit(ORDER_LINE, "allowsNull = N; \n            columnName = \"product_id\"; \n            name = productID; ",
				"allowsNull = Y; \n            columnName = \"article_id\"; \n            name = articleID; ");
		edit(ORDER_LINE, "sourceAttribute = productID;", "sourceAttribute = articleID;");
		edit(ORDER_LINE, "attributesUsedForLocking = (id, orderID, price, productID, quantity);", "attributesUsedForLocking = (articleID, id, orderID, price, quantity);");
	}

	/**
	 * Gives the Shop model's ProductTag one table in the earlier version, and
	 * another now.
	 */
	private void renameProductTag(String from, String to) throws IOException {
		editEarlier("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"" + from + "\";");
		edit("Shop.eomodeld/ProductTag.plist", "externalName = \"product_tag\";", "externalName = \"" + to + "\";");
	}

	/**
	 * Adds an entity whose table has an id column alone to the Shop model in a
	 * folder.
	 */
	private static void addModelEntity(Path resources, String entity, String table) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop.Company\"; name = Company; }, \n",
				"        {className = \"com.example.shop.Company\"; name = Company; }, \n        {className = \"com.example.shop." + entity + "\"; name = " + entity + "; }, \n");
		Files.write(model.resolve(entity + ".plist"), Arrays.asList("{", "    attributes = ({allowsNull = N; columnName = id; name = id; prototypeName = id; }); ", "    attributesUsedForLocking = (id); ",
				"    className = \"com.example.shop." + entity + "\"; ", "    classProperties = (); ", "    externalName = " + table + "; ", "    name = " + entity + "; ",
				"    primaryKeyAttributes = (id); ", "}"));
	}

	/**
	 * Takes an entity that {@link #addModelEntity} added out of the Shop model
	 * in a folder again.
	 */
	private static void removeModelEntity(Path resources, String entity) throws IOException {
		Path model = resources.resolve("Shop.eomodeld");
		replace(model.resolve("index.eomodeld"), "        {className = \"com.example.shop." + entity + "\"; name = " + entity + "; }, \n", "");
		Files.delete(model.resolve(entity + ".plist"));
	}

	/**
	 * Gives the Shop model in a folder a list of the tables and columns that it
	 * keeps.
	 */
	private static void keep(Path resources, String... names) throws IOException {
		List<String> quoted = new ArrayList<>();
		for (String name : names) {
			quoted.add("\"" + name + "\"");
		}
		replace(resources.resolve("Shop.eomodeld/index.eomodeld"), "    userInfo = {", "    userInfo = {\"eogen.keep\" = (" + String.join(", ", quoted) + "); ");
	}

	/**
	 * Adds a Notes model, whose one entity, Note, has the table note, to a
	 * folder.
	 */
	private static void addNotes(Path resources) throws IOException {
		addModel(resources, "Notes", "Note", "note", "");
	}

	/**
	 * Adds a model with one entity, whose table has an id column, and others,
	 * to a folder.
	 */
	private static void addModel(Path resources, String model, String entity, String table, String attributes) throws IOException {
		Path folder = Files.createDirectories(resources.resolve(model + ".eomodeld"));
		String className = "com.example." + model.toLowerCase(Locale.ROOT) + "." + entity;
		Files.write(folder.resolve("index.eomodeld"), Arrays.asList("{", "    EOModelVersion = \"2.1\"; ", "    adaptorName = JDBC; ", "    connectionDictionary = {}; ",
				"    entities = ({className = \"" + className + "\"; name = " + entity + "; }); ", "}"));
		Files.write(folder.resolve(entity + ".plist"), Arrays.asList("{", "    attributes = (" + attributes + "{allowsNull = N; columnName = id; name = id; prototypeName = id; }); ",
				"    attributesUsedForLocking = (id); ", "    className = \"" + className + "\"; ", "    classProperties = (); ", "    externalName = " + table + "; ", "    name = " + entity + "; ",
				"    primaryKeyAttributes = (id); ", "}"));
	}

	/**
	 * Commits everything in the fixture's copy, in a new repository the first
	 * time.
	 *
	 * @return the commit's short name
	 */
	private String commit(String message) throws IOException, InterruptedException {
		Path project = fixture.resolve(".");
		if (!Files.isDirectory(project.resolve(".git"))) {
			git(project, "init", "-q");
		}
		git(project, "add", "-A");
		git(project, "-c", "user.name=eogen", "-c", "user.email=eogen@example.com", "commit", "-q", "-m", message);
		return git(project, "rev-parse", "--short", "HEAD").trim();
	}

	/**
	 * Gives the fixture's Order a to-one relationship, memo, to Notes's Note.
	 */
	private void addMemo() throws IOException {
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + "        {allowsNull = Y; columnName = \"memo_id\"; name = memoID; prototypeName = id; }, \n");
		edit(ORDER, "    relationships = (\n",
				"    relationships = (\n        {destination = Note; isToMany = N; joinSemantic = EOInnerJoin; joins = ({destinationAttribute = id; sourceAttribute = memoID; }); name = memo; }, \n");
	}

	/**
	 * Adds an attribute to Order, now and in the earlier version, whose
	 * {@code JsonObject} goes to a {@code jsonb} column as a string, so that no
	 * call makes its column.
	 */
	private void addMetadata() throws IOException {
		String attribute = "        {adaptorValueConversionClassName = \"com.example.JsonConversion\"; adaptorValueConversionMethodName = jsonObjectToString; allowsNull = Y; "
				+ "columnName = metadata; externalType = jsonb; factoryMethodArgumentType = EOFactoryMethodArgumentIsNSString; name = metadata; "
				+ "valueClassName = \"javax.json.JsonObject\"; valueFactoryClassName = \"com.example.JsonConversion\"; valueFactoryMethodName = jsonObjectFromString; }, \n";
		edit(ORDER, ATTRIBUTES, ATTRIBUTES + attribute);
		editEarlier(ORDER, ATTRIBUTES, ATTRIBUTES + attribute);
	}

	/**
	 * Returns the folder of the migrations that eogen is expected to write for
	 * the fixture. Those for the corpus models are in the corpus.
	 */
	private static Path expected() throws URISyntaxException {
		return Paths.get(MigrationTest.class.getResource("/migrations").toURI());
	}

	private MigrationOptions options() {
		MigrationOptions options = new MigrationOptions();
		options.setFrom(earlier.toString());
		return options;
	}

	private MigrationResult generate() throws EOGeneratorException {
		return fixture.generator().generateMigrations(options(), true);
	}

	private static ModelMigration created(MigrationResult result) {
		assertThat(result.getCreated()).as("migrations, with %s", result.getFindings()).hasSize(1);
		return result.getCreated().get(0);
	}

	private static String read(MigrationResult result) throws IOException {
		return new String(Files.readAllBytes(created(result).getFile().toPath()), StandardCharsets.UTF_8);
	}

	private static List<String> lines(MigrationResult result) throws IOException {
		return Arrays.asList(read(result).split("\n", -1));
	}

	/**
	 * Returns the lines of a migration's upgrade method, without their
	 * indentation.
	 */
	private static List<String> upgrade(MigrationResult result) throws IOException {
		List<String> lines = lines(result);
		int start = lines.indexOf("\tpublic void upgrade(EOEditingContext editingContext, ERXMigrationDatabase database) throws Throwable {");
		assertThat(start).isNotNegative();
		List<String> body = new ArrayList<>();
		for (String line : lines.subList(start + 1, lines.size())) {
			if (line.equals("\t}")) {
				break;
			}
			assertThat(line.isEmpty() || line.startsWith("\t\t")).as(line).isTrue();
			body.add(line.isEmpty() ? line : line.substring(2));
		}
		return body;
	}

	private void edit(String file, String from, String to) throws IOException {
		replace(fixture.resolve("src/main/resources").resolve(file), from, to);
	}

	private void editEarlier(String file, String from, String to) throws IOException {
		replace(earlier.resolve(file), from, to);
	}

	private static void replace(Path file, String from, String to) throws IOException {
		String contents = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
		assertThat(contents).as(file.toString()).containsOnlyOnce(from);
		Files.write(file, contents.replace(from, to).getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Fills in a migration's gaps for a rename, as their comments say to: takes
	 * out the lines that go, and puts the calls that a comment offers, without
	 * their slashes, in place of the first of them.
	 *
	 * @param taken what each line that goes contains, one of them
	 * @return the migration
	 */
	private static ModelMigration fillIn(MigrationResult result, String... taken) throws IOException {
		List<String> filled = new ArrayList<>();
		List<String> calls = new ArrayList<>();
		int first = -1;
		boolean offered = false;
		for (String line : lines(result)) {
			String text = line.trim();
			if (text.startsWith("// ")) {
				if (text.startsWith("// Either way, ")) {
					offered = false;
				} else if (offered) {
					calls.add("\t\t" + text.substring(3));
				} else {
					offered = text.endsWith(":");
				}
			} else if (Stream.of(taken).anyMatch(text::contains)) {
				first = first < 0 ? filled.size() : first;
			} else if (!text.equals("EOGEN_GAP;")) {
				filled.add(line);
			}
		}
		assertThat(calls).isNotEmpty();
		filled.addAll(first, calls);
		Files.write(created(result).getFile().toPath(), filled, StandardCharsets.UTF_8);
		return created(result);
	}

	/**
	 * Compiles classes against stubs of Wonder's API into a folder, with the
	 * stubs' classes, and checks that they compile.
	 */
	private static void compile(Path classes, Path... files) throws IOException, URISyntaxException {
		List<File> sources = stubs();
		for (Path file : files) {
			sources.add(file.toFile());
		}
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		boolean compiled;
		try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
			compiled = compiler.getTask(null, fileManager, diagnostics, Arrays.asList("-d", classes.toString(), "-proc:none", "-encoding", "UTF-8"), null,
					fileManager.getJavaFileObjectsFromFiles(sources)).call();
		}
		assertThat(compiled).as("%s", diagnostics.getDiagnostics()).isTrue();
	}

	/**
	 * Runs a migration's {@code upgrade} method on a database, as
	 * {@code ERXMigrator} does: in a transaction, which it then commits. The
	 * migration and what it calls are the stubs of Wonder's API, compiled.
	 *
	 * @param migration a migration with no gaps
	 * @param database the database
	 * @param synchronizationFactory the class of the stub that has the
	 *        statements of the database's plugin
	 */
	private void run(ModelMigration migration, FakeDatabase database, String synchronizationFactory) throws Exception {
		Path classes = Files.createTempDirectory(temp, "classes");
		compile(classes, migration.getFile().toPath());
		try (URLClassLoader loader = new URLClassLoader(new URL[] { classes.toUri().toURL() }, MigrationTest.class.getClassLoader())) {
			Class<?> factoryClass = loader.loadClass(NO_PLUGIN);
			Class<?> adaptorClass = loader.loadClass("com.webobjects.eoaccess.EOAdaptor");
			Class<?> channelClass = loader.loadClass("com.webobjects.eoaccess.EOAdaptorChannel");
			Class<?> databaseClass = loader.loadClass("er.extensions.migration.ERXMigrationDatabase");
			Object adaptor = adaptorClass.getConstructor(factoryClass).newInstance(loader.loadClass(synchronizationFactory).getConstructor().newInstance());
			Object context = loader.loadClass("com.webobjects.jdbcadaptor.JDBCContext").getConstructor(adaptorClass, Connection.class).newInstance(adaptor, database.getConnection());
			Object channel = channelClass.getConstructor(loader.loadClass("com.webobjects.eoaccess.EOAdaptorContext")).newInstance(context);
			Object migrationDatabase = databaseClass.getMethod("database", channelClass).invoke(null, channel);
			Object instance = loader.loadClass(migration.getClassName()).getConstructor().newInstance();
			try {
				instance.getClass().getMethod("upgrade", loader.loadClass("com.webobjects.eocontrol.EOEditingContext"), databaseClass).invoke(instance, null, migrationDatabase);
			} catch (InvocationTargetException e) {
				throw new AssertionError(migration.getClassName() + " failed: " + e.getCause(), e.getCause());
			}
		}
		database.commit();
	}

	private static List<File> stubs() throws IOException, URISyntaxException {
		try (Stream<Path> stubs = Files.walk(Paths.get(MigrationTest.class.getResource("/wonder").toURI()))) {
			return stubs.filter(path -> path.toString().endsWith(".java")).map(Path::toFile).collect(Collectors.toCollection(ArrayList::new));
		}
	}

	/**
	 * Compiles the migrations that a result created against stubs of Wonder's
	 * API, and checks that the only errors are at their gaps.
	 */
	private void assertCompilesButAtGaps(MigrationResult result) throws IOException, URISyntaxException {
		List<File> sources = stubs();
		List<String> gaps = new ArrayList<>();
		for (ModelMigration migration : result.getCreated()) {
			sources.add(migration.getFile());
		}
		for (Finding finding : result.getFindings()) {
			if (Finding.MIGRATION_GAP.equals(finding.getCode())) {
				gaps.add(new File(finding.getFile()).getName() + ":" + finding.getLine());
			}
		}
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		Path classes = Files.createTempDirectory(temp, "classes");
		try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
			compiler.getTask(null, files, diagnostics, Arrays.asList("-d", classes.toString(), "-proc:none", "-encoding", "UTF-8"), null, files.getJavaFileObjectsFromFiles(sources)).call();
		}
		List<String> errors = new ArrayList<>();
		for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
			if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
				errors.add(new File(diagnostic.getSource().toUri()).getName() + ":" + diagnostic.getLineNumber());
			}
		}
		assertThat(errors).as("%s", diagnostics.getDiagnostics()).containsExactlyInAnyOrderElementsOf(gaps);
	}

	private static String git(Path folder, String... arguments) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(Arrays.asList(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertThat(process.waitFor()).as(output).isZero();
		return output;
	}
}
