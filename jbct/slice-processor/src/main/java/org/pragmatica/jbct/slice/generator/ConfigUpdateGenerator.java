// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.io.PrintWriter;
import java.util.ArrayList;

import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.camelToSnakeCase;


/// Generates the `notifyConfigUpdate(...)` method of the slice adapter: one branch per config section the slice
/// depends on, parsing the committed section and refreshing the live handle.
final class ConfigUpdateGenerator {
    private final ResourceProvisioningGenerator resources;

    ConfigUpdateGenerator(ResourceProvisioningGenerator resources) {
        this.resources = resources;
    }

    /// Generate the notifyConfigUpdate static method for config runtime notification.
    ///
    /// Generates a method that parses config sections and calls update methods on the slice
    /// only when the parsed config differs from the previous value (diff detection at call site).
    void generateNotifyConfigUpdateMethod(PrintWriter out,
                                          SliceModel model,
                                          ImportTracker importTracker,
                                          boolean jsonSettings) {
        var sliceName = model.simpleName();
        var factoryName = sliceName + "Factory";

        if (model.hasConfigUpdateSubscriptions()) {
            out.println("    private static final Logger configLog = LoggerFactory.getLogger(" + factoryName
                       + ".class);");
            out.println();
        }

        out.println("    public static void notifyConfigUpdate(Object sliceInstance, String section, ConfigFacade config) {");
        if (jsonSettings) {
            // The handle re-reads the slice's configuration itself; `config` is not needed.
            out.println("        if (\"json\".equals(section) && sliceInstance instanceof Slice deployed) {");
            out.println("            deployed.jsonCodecSettings().refresh();");
            out.println("        }");
        }

        for (var method : model.configUpdateMethods()) {
            for (var configSub : method.reactiveOfCategory("config-update")) {
                var configSection = escapeJavaString(configSub.qualifier().configSection());

                generateConfigUpdateBranch(out, model, method, configSection, sliceName, importTracker);
            }
        }

        out.println("    }");
    }

    private void generateConfigUpdateBranch(PrintWriter out,
                                            SliceModel model,
                                            MethodModel method,
                                            String configSection,
                                            String sliceName,
                                            ImportTracker importTracker) {
        var paramType = method.parameters().getFirst().type().toString();
        var configTypeName = importTracker.use(paramType);
        var configDep = findConfigDependencyForType(model, paramType);

        out.println("        if (\"" + configSection + "\".equals(section)) {");
        out.println("            var parsed = " + generateConfigParseExpression(configDep,
                                                                                configSection,
                                                                                configTypeName,
                                                                                importTracker)
                   + ";");
        out.println("            parsed.onSuccess(c -> ((" + sliceName + ") sliceInstance)." + method.name() + "(c));");
        out.println("            parsed.onFailure(cause -> configLog.warn(\"Config parse failed for section {}: {}\", section, cause.message()));");
        out.println("        }");
    }

    private String generateConfigParseExpression(Option<DependencyModel> configDep,
                                                 String configSection,
                                                 String configTypeName,
                                                 ImportTracker importTracker) {
        return configDep.fold(() -> "Result.success(new " + configTypeName + "())",
                              dep -> generateConfigParseFromDep(dep, configSection, configTypeName, importTracker));
    }

    private String generateConfigParseFromDep(DependencyModel dep,
                                              String configSection,
                                              String configTypeName,
                                              ImportTracker importTracker) {
        var factoryParams = resources.analyzeConfigRecordFactory(dep, importTracker);

        if (factoryParams.isEmpty()) {
            return "Result.success(new " + configTypeName + "())";
        }

        var factoryMethod = lowercaseFirst(dep.interfaceSimpleName());
        var accessExprs = new ArrayList<String>();
        var leafNames = new ArrayList<String>();

        for (int i = 0; i < factoryParams.size(); i++) {
            var param = factoryParams.get(i);
            var tomlKey = camelToSnakeCase(param.name());

            accessExprs.add(param.configAccessExpression("config", configSection, tomlKey));
            leafNames.add("c" + (i + 1));
        }

        if (accessExprs.size() > BatchedAll.MAX_FLAT_ARITY) {
            return BatchedAll.renderConfigExpression("Result", accessExprs, leafNames, configTypeName, factoryMethod, "");
        }

        var sb = new StringBuilder();

        sb.append("Result.all(\n");
        for (int i = 0; i < accessExprs.size(); i++) {
            var comma = (i < accessExprs.size() - 1)
                        ? ","
                        : "";

            sb.append("                ").append(accessExprs.get(i)).append(comma).append("\n");
        }

        sb.append("            ).flatMap(").append(configTypeName).append("::").append(factoryMethod).append(")");

        return sb.toString();
    }

    private Option<DependencyModel> findConfigDependencyForType(SliceModel model, String paramType) {
        return Option.from(model.dependencies()
                                .stream()
                                .filter(DependencyModel::isConfigurationSection)
                                .filter(dep -> dep.interfaceQualifiedName()
                                                  .equals(paramType))
                                .findFirst());
    }
}
