package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.import.StructuredDocumentParser
import com.example.domain.model.SupplierParsingRule
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramTextField
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme

@Composable
fun VisualColumnMapperDialog(
    supplierRfc: String?,
    supplierName: String,
    previewRows: List<StructuredDocumentParser.VisualColumnPreviewRow>,
    appliedRule: SupplierParsingRule?,
    isOnline: Boolean,
    onDismiss: () -> Unit,
    onApply: (
        codeColumnIndex: Int?,
        quantityColumnIndex: Int?,
        unitColumnIndex: Int?,
        descriptionColumnIndex: Int?,
        codePlacement: String,
        separator: String?,
        codeRegex: String?,
        templateId: String,
        formatVersion: Long,
        headerMarkers: List<String>,
        ignoredKeywords: List<String>,
        saveAsSupplierTemplate: Boolean,
    ) -> Unit,
) {
    val ext = MatherramTheme.colors
    val maxColumns = remember(previewRows) {
        (previewRows.maxOfOrNull { it.cells.size } ?: 4).coerceIn(1, 10)
    }

    var codeCol by remember(appliedRule) {
        mutableStateOf(appliedRule?.codeColumnIndex?.toString().orEmpty())
    }
    var qtyCol by remember(appliedRule) {
        mutableStateOf(appliedRule?.quantityColumnIndex?.toString().orEmpty())
    }
    var unitCol by remember(appliedRule) {
        mutableStateOf(appliedRule?.unitColumnIndex?.toString().orEmpty())
    }
    var descCol by remember(appliedRule) {
        mutableStateOf(appliedRule?.descriptionColumnIndex?.toString().orEmpty())
    }
    var placement by remember(appliedRule) {
        mutableStateOf(appliedRule?.codePlacement ?: "COLUMN")
    }
    var separator by remember(appliedRule) {
        mutableStateOf(appliedRule?.separator.orEmpty())
    }
    var regex by remember(appliedRule) {
        mutableStateOf(appliedRule?.codeRegex.orEmpty())
    }
    var templateId by remember(appliedRule) {
        mutableStateOf(appliedRule?.templateId?.ifBlank { "v1" } ?: "v1")
    }
    var formatVersion by remember(appliedRule) {
        mutableStateOf((appliedRule?.formatVersion ?: 1L).toString())
    }
    var headerMarkersText by remember(appliedRule) {
        mutableStateOf(appliedRule?.headerMarkers?.joinToString(", ").orEmpty())
    }
    var ignoredKeywordsText by remember(appliedRule) {
        mutableStateOf(appliedRule?.ignoredLineKeywords?.joinToString(", ").orEmpty())
    }
    var activeAssignTarget by remember { mutableStateOf("CODE") }
    var saveTemplate by remember(supplierRfc) {
        mutableStateOf(!supplierRfc.isNullOrBlank())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Text(
                text = "Mapear columnas de factura",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Text(
                    text = "Toca una celda o índice de columna en la vista previa para asignarla al campo activo.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )

                MatherramSegmentedControl(
                    options = listOf(
                        "CODE" to "Cód (${codeCol.ifBlank { "Auto" }})",
                        "QTY" to "Cant (${qtyCol.ifBlank { "Auto" }})",
                        "UNIT" to "Und (${unitCol.ifBlank { "Auto" }})",
                        "DESC" to "Desc (${descCol.ifBlank { "Auto" }})",
                    ),
                    selectedKey = activeAssignTarget,
                    onSelect = { activeAssignTarget = it },
                )

                if (previewRows.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(ext.surfaceSubtle)
                            .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                            .padding(8.dp)
                            .horizontalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (colIdx in 0 until maxColumns) {
                                val tag = buildString {
                                    if (codeCol.toIntOrNull() == colIdx) append("C")
                                    if (qtyCol.toIntOrNull() == colIdx) append("Q")
                                    if (unitCol.toIntOrNull() == colIdx) append("U")
                                    if (descCol.toIntOrNull() == colIdx) append("D")
                                }
                                Text(
                                    text = if (tag.isNotBlank()) "Col $colIdx [$tag]" else "Col $colIdx",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (tag.isNotBlank()) ext.brandRed else ext.textSecondary,
                                    modifier = Modifier
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(if (tag.isNotBlank()) ext.brandRedTint else MaterialTheme.colorScheme.surface)
                                        .border(1.dp, ext.divider, MaterialTheme.shapes.extraSmall)
                                        .clickable {
                                            when (activeAssignTarget) {
                                                "CODE" -> codeCol = colIdx.toString()
                                                "QTY" -> qtyCol = colIdx.toString()
                                                "UNIT" -> unitCol = colIdx.toString()
                                                "DESC" -> descCol = colIdx.toString()
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        previewRows.take(6).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                row.cells.forEachIndexed { colIdx, cell ->
                                    Text(
                                        text = cell.ifBlank { "—" },
                                        style = MatherramTheme.opTypography.productCode,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .clip(MaterialTheme.shapes.extraSmall)
                                            .background(MaterialTheme.colorScheme.surface)
                                            .clickable {
                                                when (activeAssignTarget) {
                                                    "CODE" -> codeCol = colIdx.toString()
                                                    "QTY" -> qtyCol = colIdx.toString()
                                                    "UNIT" -> unitCol = colIdx.toString()
                                                    "DESC" -> descCol = colIdx.toString()
                                                }
                                            }
                                            .padding(horizontal = 6.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(
                        value = codeCol,
                        onValueChange = { codeCol = it.filter(Char::isDigit) },
                        label = "Col. código",
                        placeholder = "Auto",
                        modifier = Modifier.weight(1f),
                    )
                    MatherramTextField(
                        value = qtyCol,
                        onValueChange = { qtyCol = it.filter(Char::isDigit) },
                        label = "Col. cant.",
                        placeholder = "Auto",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(
                        value = unitCol,
                        onValueChange = { unitCol = it.filter(Char::isDigit) },
                        label = "Col. unidad",
                        placeholder = "Auto",
                        modifier = Modifier.weight(1f),
                    )
                    MatherramTextField(
                        value = descCol,
                        onValueChange = { descCol = it.filter(Char::isDigit) },
                        label = "Col. desc.",
                        placeholder = "Auto",
                        modifier = Modifier.weight(1f),
                    )
                }

                MatherramSegmentedControl(
                    options = listOf(
                        "COLUMN" to "Columna",
                        "DESCRIPTION_PREFIX" to "Prefijo",
                        "AFTER_SEPARATOR" to "Separador",
                    ),
                    selectedKey = placement,
                    onSelect = { placement = it },
                )

                if (placement == "AFTER_SEPARATOR") {
                    MatherramTextField(
                        value = separator,
                        onValueChange = { separator = it },
                        label = "Separador de código (ej. - o |)",
                    )
                }

                MatherramTextField(
                    value = regex,
                    onValueChange = { regex = it },
                    label = "Regex de código opcional",
                )

                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(
                        value = templateId,
                        onValueChange = { templateId = it },
                        label = "ID plantilla",
                        modifier = Modifier.weight(1f),
                    )
                    MatherramTextField(
                        value = formatVersion,
                        onValueChange = { formatVersion = it.filter(Char::isDigit) },
                        label = "Versión",
                        modifier = Modifier.weight(0.7f),
                    )
                }

                MatherramTextField(
                    value = headerMarkersText,
                    onValueChange = { headerMarkersText = it },
                    label = "Encabezados tabla (coma)",
                    placeholder = "Ej. CLAVE, CANTIDAD, DESCRIPCION",
                )
                MatherramTextField(
                    value = ignoredKeywordsText,
                    onValueChange = { ignoredKeywordsText = it },
                    label = "Palabras ignoradas (coma)",
                    placeholder = "Ej. SUBTOTAL, IVA, DESCUENTO",
                )

                if (!supplierRfc.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(enabled = isOnline) { saveTemplate = !saveTemplate },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = saveTemplate && isOnline,
                            onCheckedChange = { if (isOnline) saveTemplate = it },
                            enabled = isOnline,
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                        Text(
                            text = "Guardar como plantilla para $supplierName ($supplierRfc)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val markers = headerMarkersText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    val ignored = ignoredKeywordsText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    onApply(
                        codeCol.toIntOrNull(),
                        qtyCol.toIntOrNull(),
                        unitCol.toIntOrNull(),
                        descCol.toIntOrNull(),
                        placement,
                        separator.trim().ifBlank { null },
                        regex.trim().ifBlank { null },
                        templateId.trim().ifBlank { "v1" },
                        formatVersion.toLongOrNull()?.coerceAtLeast(1L) ?: 1L,
                        markers,
                        ignored,
                        saveTemplate && !supplierRfc.isNullOrBlank() && isOnline,
                    )
                },
                modifier = Modifier.testTag("visual_mapper_apply_button"),
            ) {
                Text("Reprocesar", color = ext.brandRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

@Composable
fun CustomSynonymsDialog(
    customSynonyms: Map<String, String>,
    onAddSynonym: (alias: String, canonical: String) -> Unit,
    onRemoveSynonym: (alias: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = MatherramTheme.colors
    var aliasInput by remember { mutableStateOf("") }
    var canonicalInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text("Sinónimos ferreteros locales") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Text(
                    text = "Define equivalencias locales para el comparador sin conexión (ej. DESARMADOR -> DESTORNILLADOR, PERICO -> LLAVE AJUSTABLE).",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MatherramTextField(
                        value = aliasInput,
                        onValueChange = { aliasInput = it },
                        label = "Término / Alias",
                        placeholder = "Ej. PERICO",
                        modifier = Modifier.weight(1f),
                        testTag = "synonym_alias_input",
                    )
                    MatherramTextField(
                        value = canonicalInput,
                        onValueChange = { canonicalInput = it },
                        label = "Equivalente",
                        placeholder = "LLAVE AJUSTABLE",
                        modifier = Modifier.weight(1f),
                        testTag = "synonym_canonical_input",
                    )
                    IconButton(
                        enabled = aliasInput.isNotBlank() && canonicalInput.isNotBlank(),
                        onClick = {
                            onAddSynonym(aliasInput, canonicalInput)
                            aliasInput = ""
                            canonicalInput = ""
                        },
                        modifier = Modifier.testTag("add_synonym_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Agregar sinónimo",
                            tint = ext.brandRed,
                        )
                    }
                }
                HorizontalDivider(color = ext.divider)
                if (customSynonyms.isEmpty()) {
                    Text(
                        text = "Sin sinónimos personalizados aún (los sinónimos base de ferretería ya están integrados).",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textTertiary,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(customSynonyms.entries.toList(), key = { it.key }) { (alias, canonical) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .background(ext.surfaceSubtle)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "$alias -> $canonical",
                                    style = MatherramTheme.opTypography.productCode,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { onRemoveSynonym(alias) }) {
                                    Icon(
                                        imageVector = MatherramIcons.DeleteOutline,
                                        contentDescription = "Eliminar sinónimo $alias",
                                        tint = ext.statusIncident,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Listo", color = ext.brandRed)
            }
        },
    )
}
