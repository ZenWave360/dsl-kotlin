package io.zenwave360.language.zdl.internal

import io.zenwave360.language.antlr.ZdlBaseListener
import io.zenwave360.language.antlr.ZdlParser
import io.zenwave360.language.utils.JSONPath
import io.zenwave360.language.utils.appendTo
import io.zenwave360.language.utils.appendToList
import io.zenwave360.language.utils.appendToWithMap
import io.zenwave360.language.utils.buildMap
import io.zenwave360.language.utils.with
import io.zenwave360.language.zdl.ZdlModel
import org.antlr.v4.kotlinruntime.ParserRuleContext
import org.antlr.v4.kotlinruntime.Token
import org.antlr.v4.kotlinruntime.tree.ErrorNode
import org.antlr.v4.kotlinruntime.tree.TerminalNode
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.camelCase
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.createCRUDMethods
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.declarationToken
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.first
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getArray
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getComplexValue
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getLocations
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getOptionValue
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getText
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.getValueText
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.javadoc
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.kebabCase
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.lowerCamelCase
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.pluralize
import io.zenwave360.language.zdl.internal.ZdlListenerUtils.snakeCase
import kotlin.collections.set

/** What a `rules (Name)` can be of. */
private val RULE_OWNERS = listOf("entities", "enums", "inputs", "outputs", "events", "aggregates", "services")

class ZdlListenerImpl : ZdlBaseListener() {

    val model = ZdlModel()
    /** Deprecation warnings for the `policies` keyword. Validation clears `problems`, so these are reattached afterwards. */
    internal val policyDeprecations = mutableListOf<MutableMap<String, Any?>>()
    /** A name in a method's `@rules(...)` / `@policy(...)`, kept to warn when no rule of that name is declared. */
    private class RuleRef(val name: String, val location: IntArray)
    private val ruleRefs = mutableListOf<RuleRef>()
    /** The name of each `rules (Name)`. */
    private val ruleOwners = mutableListOf<RuleRef>()
    private val currentStack = ArrayDeque<MutableMap<String, Any?>>()
    private var currentCollection: String? = null
    private var currentParentLocation: String? = null

//    fun getModel(): ZdlModel = model

    override fun enterZdl(ctx: ZdlParser.ZdlContext) {}

    override fun enterSuffix_javadoc(ctx: ZdlParser.Suffix_javadocContext) {
        super.enterSuffix_javadoc(ctx)
    }

    override fun enterGlobal_javadoc(ctx: ZdlParser.Global_javadocContext) {
        model.put("javadoc", javadoc(ctx))
    }

    override fun enterLegacy_constants(ctx: ZdlParser.Legacy_constantsContext) {
        ctx.LEGACY_CONSTANT().map { it.text }.map { it.split(Regex(" *= *")) }.forEach { c ->
            model.appendTo("constants", c[0], c[1])
        }
    }

    override fun enterImport_(ctx: ZdlParser.Import_Context) {
        val name = getText(ctx.import_key())
        val value = getValueText(ctx.import_value()?.string())
        model.appendToList("imports", buildMap()
            .with("key", name)
            .with("value", value))
    }

    override fun enterConfig_option(ctx: ZdlParser.Config_optionContext) {
        val name = ctx.field_name().text
        val value = getComplexValue(ctx.complex_value())
        model.appendTo("config", name, value)
        model.setLocation("config.$name", getLocations(ctx))
        model.setLocation("config.$name.value", getLocations(ctx.complex_value()))
    }

    override fun enterConfig_cli_option(ctx: ZdlParser.Config_cli_optionContext) {
        val keyword = getText(ctx.keyword())!!
        val value = getText(ctx.simple())
        model.appendTo("cliOptions", keyword, value)
        val location = "cliOptions.$keyword"
        model.setLocation(location, getLocations(ctx))
        ctx.simple()?.let { model.setLocation("$location.value", getLocations(it)) }
    }

    override fun enterApi(ctx: ZdlParser.ApiContext) {
        val name = getText(ctx.api_name())!!
        val type = getText(ctx.api_type())
        val role = when {
            ctx.api_role() != null -> getText(ctx.api_role())
            type == "zdl" -> "client"
            else -> "provider"
        }
        val uri = getValueText(ctx.api_uri()?.string())
        val jd = javadoc(ctx.javadoc())
        val apiModel = buildMap()
            .with("name", name)
            .with("type", type)
            .with("role", role)
            .with("uri", uri)
            .with("javadoc", jd)
            .with("options", buildMap())
            .with("config", buildMap())
        apiModel.appendTo("config", "uri", uri)

        currentStack.addLast(apiModel)
        model.appendTo("apis", name, apiModel)

        val apiLocation = "apis.$name"
        currentParentLocation = apiLocation
        model.setLocation(apiLocation, getLocations(ctx))
        model.setLocation("$apiLocation.name", getLocations(ctx.api_name()))
        model.setLocation("$apiLocation.type", getLocations(ctx.api_type()))
        ctx.api_role()?.let { model.setLocation("$apiLocation.role", getLocations(it)) }
        ctx.api_uri()?.let { model.setLocation("$apiLocation.uri", getLocations(it)) }
    }

    override fun enterApi_config(ctx: ZdlParser.Api_configContext) {
        val name = ctx.field_name().text
        val value = getComplexValue(ctx.complex_value())
        if ("uri" == name && currentStack.last()["uri"] == null) {
            currentStack.last()["uri"] = value
            model.setLocation("apis.${currentStack.last()["name"]}.uri", getLocations(ctx.complex_value()))
        }
        currentStack.last().appendTo("config", name, value)
    }

    override fun exitApi(ctx: ZdlParser.ApiContext) { 
        currentStack.removeLast()
        currentParentLocation = null
    }

    override fun enterPlugin(ctx: ZdlParser.PluginContext) {
        val name = getText(ctx.plugin_name())!!
        val jd = javadoc(ctx.javadoc())
        val disabled = ctx.plugin_disabled().DISABLED() != null
        val inherit = ctx.plugin_options()?.plugin_options_inherit()?.text ?: true
        currentStack.addLast(
            buildMap()
            .with("name", name)
            .with("javadoc", jd)
            .with("disabled", disabled)
            .with("options", buildMap().with("inherit", inherit))
        )
        model.appendToList("pluginsList", currentStack.last())

        val location = "pluginsList.${pluginInstanceCount() - 1}"
        currentParentLocation = location
        model.setLocation(location, getLocations(ctx))
        model.setLocation("$location.name", getLocations(ctx.plugin_name()))
        model.setLocation("$location.javadoc", getLocations(ctx.javadoc()))
        if (ctx.plugin_disabled().DISABLED() != null) {
            model.setLocation("$location.disabled", getLocations(ctx.plugin_disabled()))
        }
        ctx.plugin_options()?.let { po ->
            model.setLocation("$location.options", getLocations(po))
            po.plugin_options_inherit()?.let { model.setLocation("$location.options.inherit", getLocations(it)) }
        }
    }

    override fun enterPlugin_config_option(ctx: ZdlParser.Plugin_config_optionContext) {
        val name = getText(ctx.field_name())!!
        val value = getComplexValue(ctx.complex_value())
        currentStack.last().appendTo("config", name, value)
        val location = "$currentParentLocation.config.$name"
        model.setLocation(location, getLocations(ctx))
        model.setLocation("$location.value", getLocations(ctx.complex_value()))
    }

    override fun enterPlugin_config_cli_option(ctx: ZdlParser.Plugin_config_cli_optionContext) {
        val keyword = getText(ctx.keyword())!!
        val value = getText(ctx.simple())
        currentStack.last().appendTo("cliOptions", keyword, value)
        val location = "$currentParentLocation.cliOptions.$keyword"
        model.setLocation(location, getLocations(ctx))
        ctx.simple()?.let { model.setLocation("$location.value", getLocations(it)) }
    }

    override fun exitPlugin(ctx: ZdlParser.PluginContext) {
        currentStack.removeLast()
        currentParentLocation = null
    }

    @Suppress("UNCHECKED_CAST")
    private fun pluginInstanceCount(): Int = (model["pluginsList"] as? List<*>)?.size ?: 0

    override fun enterPolicies(ctx: ZdlParser.PoliciesContext) {
        ctx.policy_aggregate()?.let { owner -> getLocations(owner)?.let { ruleOwners += RuleRef(getText(owner) ?: return@let, it) } }
        val token = ctx.start ?: return
        if (token.text != "policies") return
        policyDeprecations += mutableMapOf(
            "path" to "policies",
            "location" to tokenRange(token),
            "value" to "policies",
            "message" to "'policies' is deprecated, use 'rules'.",
            "severity" to "WARNING",
        )
    }

    override fun enterPolicie_body(ctx: ZdlParser.Policie_bodyContext) {
        val name = getText(ctx.policie_name())!!
        val value = getValueText(ctx.policie_value().simple())
        val aggregate = getText((ctx.getParent()?.getParent() as ZdlParser.PoliciesContext).policy_aggregate())
        // keyed by "<aggregate>.<name>" (just "<name>" without aggregate) so equal names under different aggregates do not collide
        val key = if (aggregate != null) "$aggregate.$name" else name
        // `rules` is the model key. `policies` stays filled so zenwave-sdk templates keep working.
        val options = relationshipOptions(ctx.annotations().option())
        val body = buildMap().with("name", name).with("value", value).with("aggregate", aggregate)
            .with("options", options)
            .with("javadoc", javadoc(ctx.javadoc()))
        val entry = buildMap().with(key, body)
        model.appendToWithMap("rules", entry)
        model.appendToWithMap("policies", entry)
        super.enterPolicie_body(ctx)
    }

    private fun tokenRange(token: Token): IntArray {
        val text = token.text ?: ""
        return intArrayOf(
            token.startIndex,
            token.stopIndex + 1,
            token.line,
            token.charPositionInLine,
            token.line,
            token.charPositionInLine + text.length,
        )
    }

    /** The range of an element, which has its doc comment and annotations, and the line where it is declared. */
    private fun locate(path: String, ctx: ParserRuleContext) {
        model.setLocation(path, getLocations(ctx))
        declare(path, ctx)
    }

    private fun declare(path: String, ctx: ParserRuleContext) {
        declarationToken(ctx)?.let { model.setDeclaration(path, it.line) }
    }

    override fun enterEntity(ctx: ZdlParser.EntityContext) {
        val entity = ctx.entity_definition()
        val name = entity.entity_name().text
        val jd = javadoc(ctx.javadoc())
        val tableName = getText(entity.entity_table_name())
        currentStack.addLast(processEntity(name, jd, tableName).with("type", "entities"))
        model.appendTo("entities", name, currentStack.last())
        currentCollection = "entities"

        val entityLocation = "$currentCollection.$name"
        currentParentLocation = entityLocation
        locate(entityLocation, ctx)
        model.setLocation("$entityLocation.name", getLocations(entity.entity_name()))
        model.setLocation("$entityLocation.tableName", getLocations(entity.entity_table_name()))
        model.setLocation("$entityLocation.body", getLocations(ctx.entity_body()))
    }

    override fun exitEntity(ctx: ZdlParser.EntityContext) { currentStack.removeLast() }

    private fun processEntity(name: String, javadoc: String?, tableName: String?): MutableMap<String, Any?> {
        val className = camelCase(name)!!
        val instanceName = lowerCamelCase(className)!!
        val kebab = kebabCase(name)!!
        return buildMap()
            .with("name", name)
            .with("className", className)
            .with("tableName", tableName ?: snakeCase(name))
            .with("instanceName", instanceName)
            .with("classNamePlural", pluralize(name))
            .with("instanceNamePlural", pluralize(instanceName))
            .with("kebabCase", kebab)
            .with("kebabCasePlural", pluralize(kebab))
            .with("javadoc", javadoc)
            .with("options", buildMap())
            .with("fields", buildMap())
    }

    override fun enterOption(ctx: ZdlParser.OptionContext) {
        // annotations of a rule are read by enterPolicie_body, they do not belong to the element on the stack
        if (ctx.getParent()?.getParent() is ZdlParser.Policie_bodyContext) return
        val name = ctx.option_name().text.replace("@", "")
        val value = getOptionValue(ctx.option_value())
        if (currentStack.isNotEmpty()) {
            currentStack.last().appendTo("options", name, value)
            currentStack.last().appendToList("optionsList", buildMap().with("name", name).with("value", value))
            
            // Use currentParentLocation to build option path
            if (currentParentLocation != null) {
                val optionLocation = "$currentParentLocation.options.$name"
                model.setLocation(optionLocation, getLocations(ctx))
                model.setLocation("$optionLocation.name", getLocations(ctx.option_name()))
                
                // Track option value location
                ctx.option_value()?.let { optionValueCtx ->
                    model.setLocation("$optionLocation.value", getLocations(optionValueCtx))
                    
                    // Track nested structure if complex value
                    optionValueCtx.complex_value()?.let { complexValueCtx ->
                        trackComplexValueLocations(optionLocation, complexValueCtx)
                    }
                }
                // every occurrence of a repeated annotation, such as several `@transition`, by its place in optionsList
                val optionsList = currentStack.last()["optionsList"] as List<*>
                model.setLocation("$currentParentLocation.optionsList.${optionsList.lastIndex}", getLocations(ctx))
            }
        }
        super.enterOption(ctx)
    }

    private fun trackComplexValueLocations(baseLocationPath: String, ctx: ZdlParser.Complex_valueContext) {
        // Track value if present
        ctx.value()?.let { valueCtx ->
            // Track object properties
            valueCtx.object_()?.pair()?.forEachIndexed { index, pair ->
                val key = getValueText(pair.string())?.toString() ?: return@forEachIndexed
                val propertyPath = "$baseLocationPath.value.$key"
                model.setLocation(propertyPath, getLocations(pair))
            }
            
            // Track array elements
            valueCtx.array()?.value()?.forEachIndexed { index, element ->
                val elementPath = "$baseLocationPath.value[$index]"
                model.setLocation(elementPath, getLocations(element))
            }
        }
        
        // Track pairs (key: value syntax)
        ctx.pairs()?.pair()?.forEachIndexed { index, pair ->
            val key = getValueText(pair.string())?.toString() ?: return@forEachIndexed
            val propertyPath = "$baseLocationPath.value.$key"
            model.setLocation(propertyPath, getLocations(pair))
        }
        
        // Track array_plain (simple array syntax)
        ctx.array_plain()?.simple()?.forEachIndexed { index, element ->
            val elementPath = "$baseLocationPath.value[$index]"
            model.setLocation(elementPath, getLocations(element))
        }
    }

    override fun enterField(ctx: ZdlParser.FieldContext) {
        val name = getText(ctx.field_name())!!
        var type = ctx.field_type()?.ID()?.text
        val initialValue = ctx.field_initialization()?.field_initial_value()?.let { getValueText(it.simple()) }
        val jd = javadoc(first(ctx.javadoc(), ctx.suffix_javadoc()))
        val isEnum = false
        val isEntity = false
        var isArray = ctx.field_type().ARRAY() != null
        val validations = processFieldValidations(ctx.field_validations())
        if ("byte" == type && isArray) {
            type = "byte[]"
            isArray = false
        }
        val field = buildMap()
            .with("name", name)
            .with("type", type)
            .with("initialValue", initialValue)
            .with("javadoc", jd)
            .with("comment", jd)
            .with("isEnum", isEnum)
            .with("isEntity", isEntity)
            .with("isArray", isArray)
            .with("isComplexType", false)
            .with("options", buildMap())
            .with("validations", validations)
        currentStack.last().appendTo("fields", name, field)

        val entityName = currentStack.last()["name"]
        val entityLocation = "$currentCollection.$entityName.fields.$name"
        val previousParentLocation = currentParentLocation
        currentParentLocation = entityLocation
        model.setLocation(entityLocation, getLocations(ctx))
        model.setLocation("$entityLocation.name", getLocations(ctx.field_name()))
        model.setLocation("$entityLocation.type", getLocations(ctx.field_type()))
        for (fieldValidation in ctx.field_validations()) {
            model.setLocation("$entityLocation.validations.${getText(fieldValidation.field_validation_name())}", getLocations(fieldValidation))
        }
        model.setLocation("$entityLocation.javadoc", getLocations(first(ctx.javadoc(), ctx.suffix_javadoc())))

        currentStack.addLast(field.with("_previousParentLocation", previousParentLocation))
    }

    private fun processFieldValidations(field_validations: List<ZdlParser.Field_validationsContext>?): Map<String, Any?> {
        val validations = buildMap()
        field_validations?.forEach { v ->
            val name = getText(v.field_validation_name())!!
            var value: Any? = first(getText(v.field_validation_value()), "")
            if ("pattern" == name && value != null) {
                val s = value as String
                value = s.substring(1, s.length - 1)
            }
            validations.with(name, mapOf("name" to name, "value" to value))
        }
        return validations
    }

    override fun exitField(ctx: ZdlParser.FieldContext) {
        val previousLocation = currentStack.last()["_previousParentLocation"] as? String
        currentParentLocation = previousLocation
        currentStack.removeLast()
        super.exitField(ctx)
    }

    override fun enterNested_field(ctx: ZdlParser.Nested_fieldContext) {
        val parent = ctx.getParent() as ZdlParser.FieldContext
        val parentEntity = currentStack[currentStack.size - 2]
        @Suppress("UNCHECKED_CAST")
        val parentEntityFields = parentEntity["fields"] as MutableMap<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val parentField = ArrayList(parentEntityFields.values)[parentEntityFields.size - 1] as MutableMap<String, Any?>
        val entityName = parent.field_type().ID()!!.text
        val entityJavadoc = javadoc(parent.javadoc())
        val tableName = getText(parent.entity_table_name())
        val validations = processNestedFieldValidations(ctx.nested_field_validations())
        parentField.appendToWithMap("validations", validations)
        currentStack.addLast(processEntity(entityName, entityJavadoc, tableName).with("type", currentCollection!!.split(".")[0]))
        currentStack.last().appendTo("options", "embedded", true)
        @Suppress("UNCHECKED_CAST")
        val parentFieldOptions = JSONPath.get(parentField, "options", mapOf<String, Any>()) as Map<String, Any>
        for ((k, v) in parentFieldOptions.entries) {
            currentStack.last().appendTo("options", k, v)
        }
        model.appendTo(currentCollection!!, entityName, currentStack.last())

        val entityLocation = "$currentCollection.$entityName"
        val startLocation = getLocations(parent.field_type())
        val endLocation = getLocations(ctx)
        model.setLocation(entityLocation, mergeLocations(startLocation, endLocation))
        model.setLocation("$entityLocation.name", getLocations(parent.field_type()))
        model.setLocation("$entityLocation.tableName", getLocations(parent.entity_table_name()))
        model.setLocation("$entityLocation.body", getLocations(ctx))
    }

    private fun mergeLocations(startLocation: IntArray?, endLocation: IntArray?): IntArray? {
        if (startLocation == null || endLocation == null) return null
        return intArrayOf(startLocation[0], endLocation[1], startLocation[2], startLocation[3], endLocation[4], endLocation[5])
    }

    private fun processNestedFieldValidations(field_validations: List<ZdlParser.Nested_field_validationsContext>?): Map<String, Any?> {
        val validations = buildMap()
        field_validations?.forEach { v ->
            val name = getText(v.nested_field_validation_name())!!
            val value = first(getText(v.nested_field_validation_value()), "")
            validations.with(name, mapOf("name" to name, "value" to value))
        }
        return validations
    }

    override fun exitNested_field(ctx: ZdlParser.Nested_fieldContext) { currentStack.removeLast() }

    override fun enterEnum(ctx: ZdlParser.EnumContext) {
        val name = getText(ctx.enum_name())!!
        val jd = javadoc(ctx.javadoc())
        currentStack.addLast(
            buildMap()
            .with("name", name)
            .with("type", "enums")
            .with("className", camelCase(name))
            .with("javadoc", jd)
            .with("comment", jd))
        model.appendTo("enums", name, currentStack.last())

        val entityLocation = "enums.$name"
        currentParentLocation = entityLocation
        locate(entityLocation, ctx)
        model.setLocation("$entityLocation.name", getLocations(ctx.enum_name()))
        model.setLocation("$entityLocation.body", getLocations(ctx.enum_body()))
    }

    override fun exitEnum(ctx: ZdlParser.EnumContext) { 
        currentStack.removeLast()
        currentParentLocation = null
    }

    override fun enterEnum_value(ctx: ZdlParser.Enum_valueContext) {
        val name = getText(ctx.enum_value_name())!!
        val jd = javadoc(first(ctx.javadoc(), ctx.suffix_javadoc()))
        val value = getText(ctx.enum_value_value())
        if (value != null) {
            currentStack.last().with("hasValue", true)
        }
        currentStack.last().appendTo("values", name, buildMap()
            .with("name", name)
            .with("javadoc", jd)
            .with("comment", jd)
            .with("value", value)
        )
        // no range of its own in `locations`, only its line
        declare("enums.${currentStack.last()["name"]}.values.$name", ctx)
    }

    override fun enterRelationship(ctx: ZdlParser.RelationshipContext) {
        val parent = ctx.getParent() as ZdlParser.RelationshipsContext
        val relationshipType = parent.relationship_type().text
        val relationshipName = removeJavadoc(relationshipType + "_" + relationshipDescription(ctx.relationship_from().relationship_definition()) + "_" + relationshipDescription(ctx.relationship_to().relationship_definition()))

        val relationship = buildMap().with("type", relationshipType).with("name", relationshipName)
        val location = "relationships.$relationshipName"
        model.setLocation(location, getLocations(ctx))

        if (ctx.relationship_from().relationship_definition() != null) {
            val from = getText(ctx.relationship_from().relationship_definition().relationship_entity_name())
            val fromField = getText(ctx.relationship_from().relationship_definition().relationship_field_name())
            val commentInFrom = javadoc(ctx.relationship_from().javadoc())
            val fromOptions = relationshipOptions(ctx.relationship_from().annotations().option())
            val isInjectedFieldInFromRequired = isRequired(ctx.relationship_from().relationship_definition())
            val injectedFieldInFromDescription = getText(ctx.relationship_from().relationship_definition().relationship_description_field())
            val relationshipValidations = relationshipValidations(ctx.relationship_from().relationship_definition())
            model.setLocation("$location.from.entity", getLocations(ctx.relationship_from().relationship_definition().relationship_entity_name()))
            model.setLocation("$location.from.field", getLocations(ctx.relationship_from().relationship_definition().relationship_field_name()))
            ctx.relationship_from().relationship_definition().relationship_field_validations()?.let { rf ->
                model.setLocation("$location.from.validations", getLocations(rf))
                rf.relationship_field_min()?.let { model.setLocation("$location.from.validations.min", getLocations(it)) }
                rf.relationship_field_max()?.let { model.setLocation("$location.from.validations.max", getLocations(it)) }
            }
            relationship.with("from", from)
                .with("commentInFrom", commentInFrom)
                .with("injectedFieldInFrom", fromField)
                .with("fromOptions", fromOptions)
                .with("fromValidations", relationshipValidations)
                .with("injectedFieldInFromDescription", injectedFieldInFromDescription)
                .with("isInjectedFieldInFromRequired", isInjectedFieldInFromRequired)
        }

        if (ctx.relationship_to() != null && ctx.relationship_to().relationship_definition() != null) {
            val to = getText(ctx.relationship_to().relationship_definition().relationship_entity_name())
            val toField = getText(ctx.relationship_to().relationship_definition().relationship_field_name())
            val commentInTo = javadoc(ctx.relationship_to().javadoc())
            val toOptions = relationshipOptions(ctx.relationship_to().annotations().option())
            val isInjectedFieldInToRequired = isRequired(ctx.relationship_to().relationship_definition())
            val injectedFieldInToDescription = getText(ctx.relationship_to().relationship_definition().relationship_description_field())
            val relationshipValidations = relationshipValidations(ctx.relationship_to().relationship_definition())
            model.setLocation("$location.to.entity", getLocations(ctx.relationship_to().relationship_definition().relationship_entity_name()))
            model.setLocation("$location.to.field", getLocations(ctx.relationship_to().relationship_definition().relationship_field_name()))
            ctx.relationship_to().relationship_definition().relationship_field_validations()?.let { rf ->
                model.setLocation("$location.to.validations", getLocations(rf))
                rf.relationship_field_min()?.let { model.setLocation("$location.to.validations.min", getLocations(it)) }
                rf.relationship_field_max()?.let { model.setLocation("$location.to.validations.max", getLocations(it)) }
            }
            relationship.with("to", to)
                .with("commentInTo", commentInTo)
                .with("injectedFieldInTo", toField)
                .with("toOptions", toOptions)
                .with("toValidations", relationshipValidations)
                .with("injectedFieldInToDescription", injectedFieldInToDescription)
                .with("isInjectedFieldInToRequired", isInjectedFieldInToRequired)
        }

        model.getRelationships().appendTo(relationshipType, relationshipName, relationship)
    }

    private fun isRequired(relationshipDefinitionContext: ZdlParser.Relationship_definitionContext): Boolean {
        val rf = relationshipDefinitionContext.relationship_field_validations()
        return rf?.relationship_field_required() != null
    }

    private fun relationshipValidations(relationshipDefinitionContext: ZdlParser.Relationship_definitionContext): Any? {
        val validations = buildMap()
        relationshipDefinitionContext.relationship_field_validations()?.let { rf ->
            rf.relationship_field_required()?.let {
                val name = "required"
                validations.with(name, mapOf("name" to name, "value" to true))
            }
            rf.relationship_field_min()?.let { min ->
                val name = "minlength"
                val value = getText(min.relationship_field_value())
                validations.with(name, mapOf("name" to name, "value" to value))
            }
            rf.relationship_field_max()?.let { max ->
                val name = "maxlength"
                val value = getText(max.relationship_field_value())
                validations.with(name, mapOf("name" to name, "value" to value))
            }
        }
        return validations
    }

    private fun removeJavadoc(text: String): String {
        val regex = "/\\*\\*.+?\\*/"
        var t = text.replace("\r\n", "").replace("\n", "")
        return t.replace(Regex(regex), "")
    }

    private fun relationshipDescription(ctx: ZdlParser.Relationship_definitionContext?): String {
        var description = ""
        if (ctx != null) {
            description += getText(ctx.relationship_entity_name())
            if (ctx.relationship_field_name() != null) {
                description += "{" + getText(ctx.relationship_field_name()) + "}"
            }
        }
        return description
    }

    private fun relationshipOptions(options: List<ZdlParser.OptionContext>): Map<String, Any?> {
        return options.associate { o ->
            getText(o.option_name())!!.replace("@", "") to getOptionValue(o.option_value())
        }
    }

    override fun enterService_legacy(ctx: ZdlParser.Service_legacyContext) {
        val serviceName = ctx.ID().text
        val serviceJavadoc = "Legacy service"
        val serviceAggregates = getArray(ctx.service_aggregates(), ",")
        currentStack.addLast(
            buildMap()
            .with("name", serviceName)
            .with("isLegacy", true)
            .with("className", camelCase(serviceName!!))
            .with("javadoc", serviceJavadoc)
            .with("aggregates", serviceAggregates)
            .with("options", mapOf("rest" to true))
            .with("methods", createCRUDMethods(serviceName, serviceAggregates!!))
        )
        model.appendTo("services", serviceName, currentStack.last())
    }

    override fun exitService_legacy(ctx: ZdlParser.Service_legacyContext) { currentStack.removeLast() }

    override fun enterAggregate(ctx: ZdlParser.AggregateContext) {
        val aggregateName = getText(ctx.aggregate_name())
        val jd = javadoc(ctx.javadoc())
        val aggregateRoot = getText(ctx.aggregate_root())
        currentStack.addLast(
            buildMap()
            .with("name", aggregateName)
            .with("type", "aggregates")
            .with("className", camelCase(aggregateName!!))
            .with("javadoc", jd)
            .with("aggregateRoot", aggregateRoot)
            .with("commands", buildMap())
        )
        model.appendTo("aggregates", aggregateName, currentStack.last())

        val name = currentStack.last()["name"]
        val location = "aggregates.$name"
        currentParentLocation = location
        locate(location, ctx)
        model.setLocation("$location.name", getLocations(ctx.aggregate_name()))
        model.setLocation("$location.aggregateRoot", getLocations(ctx.aggregate_root()))
    }

    override fun exitAggregate(ctx: ZdlParser.AggregateContext) {
        currentStack.removeLast()
        currentParentLocation = null
    }

    override fun enterAggregate_command(ctx: ZdlParser.Aggregate_commandContext) {
        val aggregateName = getText((ctx.getParent() as ZdlParser.AggregateContext).aggregate_name())!!
        val commandName = getText(ctx.aggregate_command_name())!!
        val location = "aggregates.$aggregateName.commands.$commandName"
        currentParentLocation = location
        val parameter = ctx.aggregate_command_parameter()?.ID()?.text
        val parameterIsOptional = ctx.aggregate_command_parameter()?.OPTIONAL() != null
        val withEvents = getServiceMethodEvents(location, ctx.with_events())
        val jd = javadoc(first(ctx.javadoc(), ctx.suffix_javadoc()))

        val method = buildMap()
            .with("name", commandName)
            .with("aggregateName", aggregateName)
            .with("parameter", parameter)
            .with("parameterIsOptional", parameterIsOptional)
            .with("transition", null)
            .with("withEvents", withEvents)
            .with("javadoc", jd)
        currentStack.last().appendTo("commands", commandName, method)
        currentStack.addLast(method)

        locate(location, ctx)
        model.setLocation("$location.name", getLocations(ctx.aggregate_command_name()))
        model.setLocation("$location.parameter", getLocations(ctx.aggregate_command_parameter()))
    }

    override fun exitAggregate_command(ctx: ZdlParser.Aggregate_commandContext) {
        readCommandResults(currentStack.last(), service = false)
        // Extract from/to transition from @transition annotation (after options have been merged)
        val transitionOption = JSONPath.get<Map<*, *>>(currentStack.last(), "options.transition")
        if (transitionOption != null) {
            val aggregateName = getText((ctx.getParent() as ZdlParser.AggregateContext).aggregate_name())!!
            val commandName = getText(ctx.aggregate_command_name())!!
            val location = "aggregates.$aggregateName.commands.$commandName"
            
            val fromValue = transitionOption["from"]
            val fromStates: List<String>? = when (fromValue) {
                is List<*> -> fromValue.map { it.toString() }
                is String -> listOf(fromValue)
                else -> null
            }
            val toStates = when (val toValue = transitionOption["to"]) {
                is List<*> -> toValue.map { it.toString() }
                else -> toValue?.toString()
            }
            currentStack.last()["transition"] = buildMap().with("from", fromStates).with("to", toStates)
        }
        currentStack.removeLast()
        val aggregateName = getText((ctx.getParent() as ZdlParser.AggregateContext).aggregate_name())!!
        currentParentLocation = "aggregates.$aggregateName"
    }

    /**
     * `@commitOn(A, B)` into `commitOn`, and every `@success`/`@failure` into `outcomes`, in the order written
     * (spec:dsl-kotlin/command-outcomes#co-r3, spec:dsl-kotlin/command-outcomes#co-r7). Aggregate commands have no
     * union, so no `commitOn`.
     */
    private fun readCommandResults(method: MutableMap<String, Any?>, service: Boolean) {
        val options = method["options"] as? Map<*, *>
        if (service) method["commitOn"] = names(options?.get("commitOn")).toMutableList()
        val optionsList = method["optionsList"] as? List<*> ?: emptyList<Any?>()
        method["outcomes"] = optionsList.mapIndexedNotNull { index, option ->
            val name = (option as? Map<*, *>)?.get("name")
            if (name != "success" && name != "failure") return@mapIndexedNotNull null
            val value = option["value"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val from = value["from"]?.let { names(it) }
            buildMap()
                .with("kind", name)
                .with("from", from)
                .with("to", value["to"]?.toString())
                .with("returns", value["returns"]?.toString())
                .with("error", value["error"]?.toString())
                .with("events", names(value["events"]))
                .with("optionIndex", index)
        }.toMutableList()
    }

    private fun names(value: Any?): List<String> = when (value) {
        null, true -> emptyList()
        is List<*> -> value.filterNotNull().map { it.toString() }
        else -> listOf(value.toString())
    }

    override fun enterService(ctx: ZdlParser.ServiceContext) {
        val serviceName = getText(ctx.service_name())!!
        val serviceJavadoc = javadoc(ctx.javadoc())
        val serviceAggregates = getArray(ctx.service_aggregates(), ",")
        currentStack.addLast(
            buildMap()
            .with("name", serviceName)
            .with("className", camelCase(serviceName))
            .with("javadoc", serviceJavadoc)
            .with("aggregates", serviceAggregates)
            .with("methods", buildMap())
        )
        model.appendTo("services", serviceName, currentStack.last())

        val name = currentStack.last()["name"]
        val location = "services.$name"
        currentParentLocation = location
        locate(location, ctx)
        model.setLocation("$location.name", getLocations(ctx.service_name()))
        model.setLocation("$location.aggregates", getLocations(ctx.service_aggregates()))
    }

    override fun exitService(ctx: ZdlParser.ServiceContext) {
        currentStack.removeLast()
        currentParentLocation = null
    }

    override fun enterService_method(ctx: ZdlParser.Service_methodContext) {
        val serviceName = getText((ctx.getParent() as ZdlParser.ServiceContext).service_name())!!
        val methodName = getText(ctx.service_method_name())!!
        val location = "services.$serviceName.methods.$methodName"
        currentParentLocation = location
        val naturalId = if (ctx.service_method_parameter_natural() != null) true else null
        val methodParamId = if (ctx.service_method_parameter_id() != null) "id" else null
        val methodParamIdIsOptional = ctx.service_method_parameter_id()?.OPTIONAL() != null
        val methodParameter = ctx.service_method_parameter()?.ID()?.text
        val methodParameterIsOptional = ctx.service_method_parameter()?.OPTIONAL() != null
        val returnTypeCtx = ctx.service_method_return()?.service_method_return_type()
        // spec:dsl-kotlin/command-outcomes#co-r1: `void` is no return type, as an absent one
        val returnType = returnTypeCtx?.ID()?.text?.takeIf { it != "void" }
        val returnTypeIsArray = returnTypeCtx?.ARRAY() != null
        val returnTypeIsOptional = returnTypeCtx?.OPTIONAL() != null
        val errorCtxs = ctx.service_method_return()?.service_method_error().orEmpty()
        // `output` is set by the post processor, once every output is known
        val errors = errorCtxs.mapNotNull { it.ID()?.text }.map { buildMap().with("name", it).with("output", false) }.toMutableList()
        val withEvents = getServiceMethodEvents(location, ctx.with_events())
        val jd = javadoc(first(ctx.javadoc(), ctx.suffix_javadoc()))

        val method = buildMap()
            .with("name", methodName)
            .with("serviceName", serviceName)
            .with("naturalId", naturalId)
            .with("paramId", methodParamId)
            .with("paramIdIsOptional", methodParamIdIsOptional)
            .with("parameter", methodParameter)
            .with("parameterIsOptional", methodParameterIsOptional)
            .with("returnType", returnType)
            .with("returnTypeIsArray", returnTypeIsArray)
            .with("returnTypeIsOptional", returnTypeIsOptional)
            .with("errors", errors)
            .with("commitOn", mutableListOf<String>())
            .with("outcomes", mutableListOf<Any?>())
            .with("transition", null)
            .with("withEvents", withEvents)
            .with("javadoc", jd)
            .with("rules", collectMethodRules(ctx.annotations()))
        currentStack.last().appendTo("methods", methodName, method)
        currentStack.addLast(method)

        locate(location, ctx)
        model.setLocation("$location.name", getLocations(ctx.service_method_name()))
        model.setLocation("$location.parameter", getLocations(ctx.service_method_parameter()))
        model.setLocation("$location.returnType", getLocations(returnTypeCtx))
        errorCtxs.forEachIndexed { i, errorCtx -> model.setLocation("$location.errors.$i", getLocations(errorCtx)) }
    }

    /**
     * ZFL-R12: names from `@rules(a, "b-c")` and from its deprecated alias `@policy(...)`.
     * `@policy` also stays in `options.policy`, which zenwave-sdk reads.
     */
    private fun collectMethodRules(annotations: ZdlParser.AnnotationsContext?): MutableList<String> {
        val names = mutableListOf<String>()
        annotations?.option()?.forEach { option ->
            val annotation = option.option_name().text
            if (annotation != "@rules" && annotation != "@policy") return@forEach
            if (annotation == "@policy") {
                policyDeprecations += mutableMapOf(
                    "path" to "policy",
                    "location" to getLocations(option),
                    "value" to "policy",
                    "message" to "'@policy' is deprecated, use '@rules'.",
                    "severity" to "WARNING",
                )
            }
            val complex = option.option_value()?.complex_value() ?: return@forEach
            val simples = mutableListOf<ZdlParser.SimpleContext>()
            complex.array_plain()?.simple()?.let { simples += it }
            complex.value()?.let { value ->
                value.simple()?.let { simples += it }
                value.array()?.value()?.forEach { item -> item.simple()?.let { simples += it } }
            }
            simples.forEach { simple ->
                val name = getValueText(simple)?.toString() ?: return@forEach
                names += name
                ruleRefs += RuleRef(name, getLocations(simple) ?: return@forEach)
            }
        }
        return names.distinct().toMutableList()
    }

    /**
     * `@rules(a, b)` is mirrored into the `policy` option, as `@policy(a, b)` would produce it, because the
     * released zenwave-sdk reads `policy`. Names from both annotations merge without duplicates.
     */
    @Suppress("UNCHECKED_CAST")
    private fun mirrorRulesAsPolicyOption(method: MutableMap<String, Any?>) {
        val options = method["options"] as? MutableMap<String, Any?> ?: return
        if (!options.containsKey("rules")) return
        val names = (method["rules"] as? List<String>).orEmpty().distinct()
        if (names.isEmpty()) return
        val value: Any = if (names.size == 1) names.single() else names.toMutableList()
        options["policy"] = value
        val optionsList = method.getOrPut("optionsList") { mutableListOf<Any?>() } as MutableList<Any?>
        optionsList.removeAll { (it as? Map<*, *>)?.get("name") == "policy" }
        optionsList.add(buildMap().with("name", "policy").with("value", value))
    }

    /** Warnings for method rule names with no rule declared in this document. Call after the walk. */
    internal fun unknownRuleWarnings(): List<MutableMap<String, Any?>> {
        // a rule is named bare (`limit`) or qualified by its aggregate (`Order.limit`, the model key)
        val rules = model["rules"] as? Map<*, *>
        val declared = (rules?.values?.mapNotNull { (it as? Map<*, *>)?.get("name")?.toString() }.orEmpty() +
            rules?.keys?.map { it.toString() }.orEmpty()).toSet()
        return ruleRefs.filter { it.name !in declared }.map {
            mutableMapOf(
                "path" to "rules",
                "location" to it.location,
                "value" to it.name,
                "message" to "No rule '${it.name}' is declared.",
                "severity" to "WARNING",
            )
        }
    }

    /** Warnings for each `rules (Name)` whose name is nothing in this document: an entity, an input, an output… Call after the walk. */
    internal fun unknownRuleOwnerWarnings(): List<MutableMap<String, Any?>> {
        val declared = RULE_OWNERS.flatMap { (model[it] as? Map<*, *>)?.keys.orEmpty() }.toSet()
        return ruleOwners.filter { it.name !in declared }.map {
            mutableMapOf(
                "path" to "rules",
                "location" to it.location,
                "value" to it.name,
                "message" to "The rules are of '${it.name}', which is not declared.",
                "severity" to "WARNING",
            )
        }
    }

    override fun exitService_method(ctx: ZdlParser.Service_methodContext) {
        mirrorRulesAsPolicyOption(currentStack.last())
        readCommandResults(currentStack.last(), service = true)
        // Extract from/to transition from @transition annotation (after options have been merged)
        val transitionOption = JSONPath.get<Map<*, *>>(currentStack.last(), "options.transition")
        if (transitionOption != null) {
            val serviceName = getText((ctx.getParent() as ZdlParser.ServiceContext).service_name())!!
            val methodName = getText(ctx.service_method_name())!!
            val location = "services.$serviceName.methods.$methodName"
            
            val fromValue = transitionOption["from"]
            val fromStates: List<String>? = when (fromValue) {
                is List<*> -> fromValue.map { it.toString() }
                is String -> listOf(fromValue)
                else -> null
            }
            val toStates = when (val toValue = transitionOption["to"]) {
                is List<*> -> toValue.map { it.toString() }
                else -> toValue?.toString()
            }
            currentStack.last()["transition"] = buildMap().with("from", fromStates).with("to", toStates)
        }
        currentStack.removeLast()
        val serviceName = getText((ctx.getParent() as ZdlParser.ServiceContext).service_name())!!
        currentParentLocation = "services.$serviceName"
    }

    private fun getServiceMethodEvents(location: String, ctx: ZdlParser.With_eventsContext?): List<Any> {
        model.setLocation("$location.withEvents", getLocations(ctx))
        val events = mutableListOf<Any>()
        ctx?.with_events_events()?.forEachIndexed { i, event ->
            event.with_events_event()?.let { e ->
                val eventName = getText(e)!!
                events.add(eventName)
                model.setLocation("$location.withEvents.$i", getLocations(e))
                model.setLocation("$location.withEvents.$eventName", getLocations(e))
            }
            event.with_events_events_or()?.let { ors ->
                val orEvents = ors.with_events_event().map { it.text }
                events.add(orEvents)
                ors.with_events_event().forEachIndexed { j, eventContext ->
                    model.setLocation("$location.withEvents.$i.$j", getLocations(eventContext))
                    model.setLocation("$location.withEvents.${getText(eventContext)}", getLocations(eventContext))
                }
            }
        }
        return events
    }

    override fun enterEvent(ctx: ZdlParser.EventContext) {
        val name = ctx.event_name().text
        val jd = javadoc(ctx.javadoc())
        val kebab = kebabCase(name)
        currentStack.addLast(
            buildMap()
            .with("name", name)
            .with("className", camelCase(name)!!)
            .with("type", "events")
            .with("kebabCase", kebab)
            .with("javadoc", jd)
            .with("fields", buildMap())
        )
        model.appendTo("events", name, currentStack.last())
        currentCollection = "events"
        model.setLocation("events.$name.name", getLocations(ctx.event_name()))
    }

    override fun exitEvent(ctx: ZdlParser.EventContext) { currentStack.removeLast() }

    override fun enterInput(ctx: ZdlParser.InputContext) {
        val name = ctx.input_name().text
        val jd = javadoc(ctx.javadoc())
        currentStack.addLast(processEntity(name, jd, null).with("type", "inputs"))
        model.appendTo("inputs", name, currentStack.last())
        currentCollection = "inputs"
        model.setLocation("inputs.$name.name", getLocations(ctx.input_name()))
    }

    override fun exitInput(ctx: ZdlParser.InputContext) { currentStack.removeLast() }

    override fun enterOutput(ctx: ZdlParser.OutputContext) {
        val name = ctx.output_name().text
        val jd = javadoc(ctx.javadoc())
        currentStack.addLast(processEntity(name, jd, null).with("type", "outputs"))
        model.appendTo("outputs", name, currentStack.last())
        currentCollection = "outputs"
        model.setLocation("outputs.$name.name", getLocations(ctx.output_name()))
    }

    override fun exitOutput(ctx: ZdlParser.OutputContext) { currentStack.removeLast() }

    override fun exitEveryRule(ctx: ParserRuleContext) { super.exitEveryRule(ctx) }
    override fun visitTerminal(node: TerminalNode) { super.visitTerminal(node) }
    override fun visitErrorNode(node: ErrorNode) { super.visitErrorNode(node) }
}

