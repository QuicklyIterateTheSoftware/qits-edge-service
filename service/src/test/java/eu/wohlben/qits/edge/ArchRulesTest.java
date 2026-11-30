package eu.wohlben.qits.edge;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.IdRules;

/**
 * The platform's shared ArchUnit rules over this repository's classes (qits-2910): refuses {@code
 * UUID.randomUUID()} outside a method annotated {@code @RandomUuid}, since new ids are minted
 * UUIDv7 with {@code Ids.newId()}. {@code eu.wohlben.qits.edge} covers {@code acme} ({@code
 * eu.wohlben.qits.edge.acme}, a compile-time dependency of this module) too.
 */
@AnalyzeClasses(
    packages = "eu.wohlben.qits.edge",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {

  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
