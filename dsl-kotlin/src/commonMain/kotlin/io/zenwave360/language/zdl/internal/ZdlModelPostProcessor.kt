package io.zenwave360.language.zdl.internal

import io.zenwave360.language.utils.JSONPath
import io.zenwave360.language.zdl.ZdlModel

class ZdlModelPostProcessor {
    companion object {
        fun postProcess(model: ZdlModel): ZdlModel {
            val aggregates = model.getAggregates()
            val entities = model.getEntities()
            val inputs = model.getInputs()
            val outputs = model.getOutputs()
            val enums = model.getEnums()
            val events = model.getEvents()

            val fields = JSONPath.get(model, "$..fields[*]", listOf<MutableMap<String, Any?>>())
            for (field in fields) {
                val type = field["type"]
                if (type != null) {
                    field["isComplexType"] = false
                    if (entities.containsKey(type)) {
                        field["isEntity"] = true
                        field["isComplexType"] = true
                    }
                    if (enums.containsKey(type)) {
                        field["isEnum"] = true
                        field["isComplexType"] = true
                    }
                    if (inputs.containsKey(type)) {
                        field["isInput"] = true
                        field["isComplexType"] = true
                    }
                    if (outputs.containsKey(type)) {
                        field["isOutput"] = true
                        field["isComplexType"] = true
                    }
                    if (events.containsKey(type)) {
                        field["isEvent"] = true
                        field["isComplexType"] = true
                    }
                }
            }

            for ((name, entityValue) in entities) {
                @Suppress("UNCHECKED_CAST")
                val entity = entityValue as? MutableMap<String, Any?> ?: continue
                val entityLifecycle = JSONPath.get<Map<*, *>>(entity, "$.options.lifecycle") ?: continue
                entity["lifecycle"] = entityLifecycle
            }

            // Copy @lifecycle from the aggregateRoot entity into the aggregate
            for ((_, aggregateValue) in aggregates) {
                @Suppress("UNCHECKED_CAST")
                val aggregate = aggregateValue as? MutableMap<String, Any?> ?: continue
                val aggregateLifecycle = JSONPath.get<Map<*, *>>(aggregate, "$.options.lifecycle")

                val aggregateRoot = aggregate["aggregateRoot"] as? String ?: continue
                @Suppress("UNCHECKED_CAST")
                val rootEntity = entities[aggregateRoot] as? MutableMap<String, Any?> ?: continue
                val entityLifecycle = JSONPath.get<Map<*, *>>(rootEntity, "$.options.lifecycle")

                val lifecycle = entityLifecycle ?: aggregateLifecycle
                rootEntity["lifecycle"] = lifecycle
                aggregate["lifecycle"] = lifecycle
            }

            val allEntitiesAndEnums = mutableMapOf<String, Any?>()
            allEntitiesAndEnums.putAll(aggregates)
            allEntitiesAndEnums.putAll(entities)
            allEntitiesAndEnums.putAll(enums)
            allEntitiesAndEnums.putAll(inputs)
            allEntitiesAndEnums.putAll(outputs)
            model["allEntitiesAndEnums"] = allEntitiesAndEnums

            // spec:dsl-kotlin/command-outcomes#co-r7: an error that names an output carries it
            val errors = JSONPath.get(model, "$.services[*].methods[*].errors[*]", listOf<MutableMap<String, Any?>>())
            for (error in errors) {
                error["output"] = outputs.containsKey(error["name"])
            }

            ZdlCopies.resolve(model)

            return model
        }
    }
}

