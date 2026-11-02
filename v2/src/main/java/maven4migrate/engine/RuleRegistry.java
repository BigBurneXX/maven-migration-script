package maven4migrate.engine;

import java.util.List;
import java.util.Optional;
import maven4migrate.rules.AntrunNashornRule;
import maven4migrate.rules.AutomaticModuleNameRule;
import maven4migrate.rules.BomPackagingRule;
import maven4migrate.rules.CombineAttributesRule;
import maven4migrate.rules.DependencyInferenceRule;
import maven4migrate.rules.DeprecatedElementsRule;
import maven4migrate.rules.DuplicateDeclarationsRule;
import maven4migrate.rules.DuplicateElementsRule;
import maven4migrate.rules.EncodingPropertiesRule;
import maven4migrate.rules.EncryptedPasswordsCheck;
import maven4migrate.rules.EnforcerRangesRule;
import maven4migrate.rules.ExtensionsCheck;
import maven4migrate.rules.FilteredResourcesCheck;
import maven4migrate.rules.FlattenPluginRule;
import maven4migrate.rules.InheritedCoordinatesRule;
import maven4migrate.rules.JavaReleaseRule;
import maven4migrate.rules.JdkProfilesCheck;
import maven4migrate.rules.LegacyExpressionsRule;
import maven4migrate.rules.LegacyLayoutCheck;
import maven4migrate.rules.LockPluginVersionsRule;
import maven4migrate.rules.MavenConfigRule;
import maven4migrate.rules.MavenPropertiesFileRule;
import maven4migrate.rules.MavenWrapperRule;
import maven4migrate.rules.ModelVersionRule;
import maven4migrate.rules.NoHttpAllowlistRule;
import maven4migrate.rules.ParentInferenceRule;
import maven4migrate.rules.ParentRelativePathRule;
import maven4migrate.rules.PhaseAliasesRule;
import maven4migrate.rules.PluginUpgradesRule;
import maven4migrate.rules.ReactorBomImportCheck;
import maven4migrate.rules.RepositoryHttpsRule;
import maven4migrate.rules.RootMarkerRule;
import maven4migrate.rules.SubprojectDiscoveryRule;
import maven4migrate.rules.SubprojectsRule;
import maven4migrate.rules.UnresolvedParentCheck;

/**
 * The single list of all rules, in execution order. <b>This is the only place to register a rule.</b>
 *
 * <p>Order matters where rules build on each other; the constraints are:
 * <ul>
 *   <li>Structural clean-ups (duplicates, invalid attributes) run first so later rules see single values.
 *   <li>{@code model-version} before everything that uses 4.1.0 features.
 *   <li>{@code legacy-expressions} early, so later rules see {@code ${project.*}} expressions.
 *   <li>{@code parent-relative-path} before {@code inherited-coordinates} before {@code parent-inference} before
 *       {@code dependency-inference} (each needs the previous result).
 *   <li>{@code subprojects} before {@code subproject-discovery}.
 *   <li>{@code plugin-upgrades} before {@code lock-plugin-versions} (locks only what is still unlocked).
 *   <li>{@code maven-properties-file} before {@code flatten-plugin} (which writes {@code maven-user.properties}).
 *   <li>{@code nohttp-allowlist} after {@code model-version} (only acts on 4.1.0 POMs).
 *   <li>Checks last; they only report.
 * </ul>
 */
public final class RuleRegistry {

    /** All rules in execution order. */
    public static final List<Rule> RULES = List.of(
            new DuplicateElementsRule(),
            new DuplicateDeclarationsRule(),
            new CombineAttributesRule(),
            new ModelVersionRule(),
            new DeprecatedElementsRule(),
            new LegacyExpressionsRule(),
            new PhaseAliasesRule(),
            new ParentRelativePathRule(),
            new SubprojectsRule(),
            new SubprojectDiscoveryRule(),
            new InheritedCoordinatesRule(),
            new ParentInferenceRule(),
            new DependencyInferenceRule(),
            new JavaReleaseRule(),
            new PluginUpgradesRule(),
            new LockPluginVersionsRule(),
            new AutomaticModuleNameRule(),
            new AntrunNashornRule(),
            new EnforcerRangesRule(),
            new MavenPropertiesFileRule(),
            new FlattenPluginRule(),
            new EncodingPropertiesRule(),
            new BomPackagingRule(),
            new RepositoryHttpsRule(),
            new RootMarkerRule(),
            new MavenConfigRule(),
            new MavenWrapperRule(),
            new NoHttpAllowlistRule(),
            new ExtensionsCheck(),
            new EncryptedPasswordsCheck(),
            new ReactorBomImportCheck(),
            new JdkProfilesCheck(),
            new LegacyLayoutCheck(),
            new FilteredResourcesCheck(),
            new UnresolvedParentCheck());

    private RuleRegistry() {}

    /** The rule with the given id. */
    public static Optional<Rule> find(String id) {
        return RULES.stream().filter(rule -> rule.info().id().equals(id)).findFirst();
    }
}
