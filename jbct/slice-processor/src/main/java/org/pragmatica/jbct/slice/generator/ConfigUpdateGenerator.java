// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;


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
    /// `out` is positioned inside the factory class body.
    void generateNotifyConfigUpdateMethod(SourceWriter out, SliceModel model, boolean jsonSettings) {
        var sliceName = model.simpleName();
        var factoryName = sliceName + "Factory";

        if (model.hasConfigUpdateSubscriptions()) {
            out.line("private static final Logger configLog = LoggerFactory.getLogger($L.class);", factoryName);
            out.blank();
        }

        out.line("public static void notifyConfigUpdate(Object sliceInstance, String section, ConfigFacade config) {");
        out.indent();
        if (jsonSettings) {
            // The handle re-reads the slice's configuration itself; `config` is not needed.
            out.line("if (\"json\".equals(section) && sliceInstance instanceof Slice deployed) {");
            out.indent();
            out.line("deployed.jsonCodecSettings().refresh();");
            out.outdent();
            out.line("}");
        }

        for (var method : model.configUpdateMethods()) {
            for (var configSub : method.reactiveOfCategory("config-update")) {
                generateConfigUpdateBranch(out,
                                           model,
                                           method,
                                           configSub.qualifier().configSection(),
                                           sliceName);
            }
        }

        out.outdent();
        out.line("}");
    }

    private void generateConfigUpdateBranch(SourceWriter out,
                                            SliceModel model,
                                            MethodModel method,
                                            String configSection,
                                            String sliceName) {
        var configType = TypeRef.of(method.parameters().getFirst().type());

        out.register(configType);
        var configDep = findConfigDependencyForType(model, configType);

        out.line("if ($S.equals(section)) {", configSection);
        out.indent();
        out.line("var parsed = $C;", generateConfigParseExpression(out, configDep, configSection, configType));
        out.line("parsed.onSuccess(c -> (($L) sliceInstance).$L(c));", sliceName, method.name());
        out.line("parsed.onFailure(cause -> configLog.warn(\"Config parse failed for section {}: {}\", section, cause.message()));");
        out.outdent();
        out.line("}");
    }

    private Code generateConfigParseExpression(SourceWriter out,
                                               Option<DependencyModel> configDep,
                                               String configSection,
                                               TypeRef configType) {
        return configDep.fold(() -> Code.of("Result.success(new $T())", configType),
                              dep -> generateConfigParseFromDep(out, dep, configSection, configType));
    }

    private Code generateConfigParseFromDep(SourceWriter out,
                                            DependencyModel dep,
                                            String configSection,
                                            TypeRef configType) {
        var factoryParams = resources.analyzeConfigRecordFactory(dep);

        if (factoryParams.isEmpty()) {
            return Code.of("Result.success(new $T())", configType);
        }

        var members = ResourceProvisioningGenerator.configAccessExpressions(factoryParams, "config", configSection);

        return ResourceProvisioningGenerator.configParseExpression(out,
                                                                   members,
                                                                   configType,
                                                                   lowercaseFirst(dep.interfaceSimpleName()),
                                                                   "");
    }

    private Option<DependencyModel> findConfigDependencyForType(SliceModel model, TypeRef paramType) {
        return Option.from(model.dependencies()
                                .stream()
                                .filter(DependencyModel::isConfigurationSection)
                                .filter(dep -> paramType.isSameAs(dep.interfaceQualifiedName()))
                                .findFirst());
    }
}
