package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.import.SpreadsheetParser
import com.example.data.remote.SupabaseConfig
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.BulkImportWizardState

/**
 * Asistente profesional de importación masiva Excel y CSV para el catálogo MATHERRAM.
 * Diseñado con estándares comerciales (Shopify POS / Odoo Inventory) para máxima velocidad y claridad.
 */
@Composable
fun BulkImportWizardDialog(
    state: BulkImportWizardState,
    isOnline: Boolean,
    onEvaluateMapping: (SpreadsheetParser.ColumnMapping) -> Unit,
    onConfirmImport: () -> Unit,
    onResumeImport: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    if (state is BulkImportWizardState.Idle) return
    val ext = MatherramTheme.colors

    AlertDialog(
        onDismissRequest = {
            if (state !is BulkImportWizardState.Importing && state !is BulkImportWizardState.Parsing) {
                onDismiss()
            }
        },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            val title = when (state) {
                BulkImportWizardState.Parsing -> "Analizando documento…"
                is BulkImportWizardState.Mapping -> "Paso 1: Asignar columnas del catálogo"
                is BulkImportWizardState.Preview -> "Paso 2: Vista previa y validación"
                is BulkImportWizardState.Importing -> "Paso 3: Sincronizando catálogo…"
                is BulkImportWizardState.Completed -> "Catálogo actualizado"
                is BulkImportWizardState.Error -> "Error en la importación"
                BulkImportWizardState.Idle -> ""
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
        },
        text = {
            when (state) {
                BulkImportWizardState.Parsing -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = MatherramSpacing.xl),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                    ) {
                        CircularProgressIndicator(color = ext.brandRed, strokeWidth = 3.dp)
                        Text(
                            text = "Procesando filas, preservando ceros iniciales y preparando validación rápida…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                        )
                    }
                }

                is BulkImportWizardState.Mapping -> {
                    val workbook = state.workbook
                    var sheetIdx by remember(state) { mutableIntStateOf(state.mapping.sheetIndex) }
                    val currentSheet = workbook.sheets.getOrElse(sheetIdx) { workbook.sheets.first() }
                    val colCount = maxOf(
                        currentSheet.headers.size,
                        currentSheet.rows.maxOfOrNull { it.size } ?: 0,
                    ).coerceAtLeast(1)

                    var nameCol by remember(state, sheetIdx) { mutableIntStateOf(state.mapping.nameCol.coerceIn(0, colCount - 1)) }
                    var code1Col by remember(state, sheetIdx) { mutableIntStateOf(state.mapping.code1Col.coerceIn(0, colCount - 1)) }
                    var code2Col by remember(state, sheetIdx) { mutableIntStateOf(state.mapping.code2Col.coerceIn(0, colCount - 1)) }
                    var unitCol by remember(state, sheetIdx) { mutableStateOf(state.mapping.unitCol) }
                    var hasHeader by remember(state, sheetIdx) { mutableStateOf(currentSheet.detectedHasHeaderRow) }

                    val effectiveHeaders = remember(currentSheet, hasHeader, colCount) {
                        if (hasHeader) {
                            currentSheet.headers.ifEmpty { (0 until colCount).map { "Columna ${it + 1}" } }
                        } else {
                            (0 until colCount).map { "Columna ${it + 1}" }
                        }
                    }

                    val sampleRows = remember(currentSheet, hasHeader) {
                        currentSheet.rows
                    }

                    val colLabels = remember(effectiveHeaders, sampleRows, colCount) {
                        (0 until colCount).map { idx ->
                            val hdr = effectiveHeaders.getOrNull(idx) ?: "Columna ${idx + 1}"
                            val sample = sampleRows.firstOrNull()?.getOrNull(idx)?.take(18).orEmpty()
                            if (sample.isNotBlank()) "$hdr (ej. $sample)" else hdr
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 440.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Text(
                            text = "Archivo: ${workbook.fileName} (${workbook.format.name}) · ${currentSheet.rows.size} filas detectadas",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (workbook.sheets.size > 1) {
                            ColumnSelectorDropdown(
                                label = "Hoja de cálculo",
                                selectedText = currentSheet.name,
                                options = workbook.sheets.mapIndexed { i, s -> i to "${s.name} (${s.rows.size} filas)" },
                                onSelect = { sheetIdx = it },
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.surfaceSubtle)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "La primera fila tiene encabezados",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = hasHeader,
                                onCheckedChange = { hasHeader = it },
                                modifier = Modifier.minimumInteractiveComponentSize(),
                            )
                        }
                        HorizontalDivider(color = ext.divider)
                        ColumnSelectorDropdown(
                            label = "Columna de Descripción / Nombre del producto *",
                            selectedText = colLabels[nameCol],
                            options = colLabels.mapIndexed { i, t -> i to t },
                            onSelect = { nameCol = it },
                        )
                        ColumnSelectorDropdown(
                            label = "Código Principal (SKU o Código de barras) *",
                            selectedText = colLabels[code1Col],
                            options = colLabels.mapIndexed { i, t -> i to t },
                            onSelect = { code1Col = it },
                        )
                        ColumnSelectorDropdown(
                            label = "Segundo Código / Equivalente (opcional)",
                            selectedText = colLabels[code2Col],
                            options = colLabels.mapIndexed { i, t -> i to t },
                            onSelect = { code2Col = it },
                        )
                        ColumnSelectorDropdown(
                            label = "Unidad de medida (opcional)",
                            selectedText = unitCol?.let { colLabels.getOrNull(it) } ?: "Predeterminado (PZA)",
                            options = listOf(-1 to "Predeterminado (PZA)") + colLabels.mapIndexed { i, t -> i to t },
                            onSelect = { unitCol = if (it < 0) null else it },
                        )

                        Spacer(Modifier.height(4.dp))
                        MatherramPrimaryButton(
                            text = "Analizar vista previa",
                            accentStyle = true,
                            onClick = {
                                onEvaluateMapping(
                                    SpreadsheetParser.ColumnMapping(
                                        sheetIndex = sheetIdx,
                                        nameCol = nameCol,
                                        code1Col = code1Col,
                                        code2Col = code2Col,
                                        unitCol = unitCol,
                                        hasHeaderRow = hasHeader,
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "bulk_import_preview_button",
                        )
                    }
                }

                is BulkImportWizardState.Preview -> {
                    val sum = state.summary
                    val flaggedRows = remember(sum) {
                        sum.items.filter {
                            it.action == SpreadsheetParser.RowAction.NEEDS_REVIEW ||
                                it.action == SpreadsheetParser.RowAction.CONFLICT_EXISTING_PRODUCTS ||
                                it.action == SpreadsheetParser.RowAction.DUPLICATE_IN_FILE ||
                                it.action == SpreadsheetParser.RowAction.INCOMPLETE
                        }.take(40)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 440.dp),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            WizardMetric("Filas leídas", sum.rowsProcessed, Modifier.weight(1f))
                            WizardMetric("Nuevos", sum.newProducts, Modifier.weight(1f))
                            WizardMetric("Modificados", sum.existingProducts, Modifier.weight(1f))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            WizardMetric("Sin cambios", sum.unchangedProducts, Modifier.weight(1f))
                            WizardMetric("No en archivo", sum.missingFromFileCount, Modifier.weight(1f))
                            WizardMetric("Duplicados", sum.duplicateRows, Modifier.weight(1f), alert = sum.duplicateRows > 0)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            WizardMetric("Conflictos", sum.conflictRows, Modifier.weight(1f), alert = sum.conflictRows > 0)
                            WizardMetric("Revisión", sum.needsReviewRows + sum.incompleteRows, Modifier.weight(1f), alert = (sum.needsReviewRows + sum.incompleteRows) > 0)
                            WizardMetric("Escrituras est.", sum.newProducts + sum.existingProducts, Modifier.weight(1f))
                        }

                        if (flaggedRows.isNotEmpty()) {
                            Text(
                                text = "Observaciones y alertas detectadas (${flaggedRows.size}):",
                                style = MaterialTheme.typography.labelMedium,
                                color = ext.statusReview,
                            )
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                                    .heightIn(max = 200.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                items(flaggedRows) { row ->
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.extraSmall)
                                            .background(ext.statusReviewSurface.copy(alpha = 0.5f))
                                            .padding(MatherramSpacing.sm),
                                    ) {
                                        Text(
                                            text = "Fila ${row.sourceRowNumber} · ${row.productName.ifBlank { "Sin descripción" }}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        )
                                        Text(
                                            text = "${row.originalCode1} / ${row.originalCode2} · ${row.reason ?: row.action.name}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = ext.textSecondary,
                                        )
                                    }
                                }
                            }
                        } else {
                            StatusTag(
                                label = "Todo listo. Sin conflictos detectados en el archivo.",
                                tone = StatusTone.CORRECT,
                            )
                        }
                    }
                }

                is BulkImportWizardState.Importing -> {
                    val fraction = (state.processed.toFloat() / state.total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                    val percent = (fraction * 100).toInt()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = MatherramSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Guardando productos ($percent%)",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        LinearProgressIndicator(
                            progress = { fraction },
                            color = ext.brandRed,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(MaterialTheme.shapes.small),
                        )
                        Text(
                            text = "${state.processed} de ${state.total} productos procesados",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    }
                }

                is BulkImportWizardState.Completed -> {
                    val b = state.batch
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        modifier = Modifier.padding(vertical = MatherramSpacing.md),
                    ) {
                        StatusTag(label = "Catálogo sincronizado exitosamente", tone = StatusTone.CORRECT)
                        Text(
                            text = "Archivo: ${b.fileName}\n• Nuevos productos: ${b.insertedCount}\n• Actualizados: ${b.updatedCount}\n• Duplicados omitidos: ${b.duplicateCount}\n• Conflictos: ${b.conflictCount}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                        )
                    }
                }

                is BulkImportWizardState.Error -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        modifier = Modifier.padding(vertical = MatherramSpacing.md),
                    ) {
                        StatusTag(label = "Error en el proceso", tone = StatusTone.INCIDENT)
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.statusIncident,
                        )
                    }
                }

                BulkImportWizardState.Idle -> Unit
            }
        },
        confirmButton = {
            when (state) {
                is BulkImportWizardState.Preview -> {
                    val totalImportable = state.summary.newProducts + state.summary.existingProducts
                    MatherramPrimaryButton(
                        text = "Importar ($totalImportable productos)",
                        enabled = totalImportable > 0 && isOnline,
                        accentStyle = true,
                        onClick = onConfirmImport,
                        modifier = Modifier.testTag("bulk_import_confirm_button"),
                    )
                }
                is BulkImportWizardState.Completed -> {
                    MatherramPrimaryButton(
                        text = "Ver catálogo actualizado",
                        onClick = onDismiss,
                        accentStyle = true,
                        modifier = Modifier.testTag("bulk_import_complete_button"),
                    )
                }
                is BulkImportWizardState.Error -> {
                    if (state.canResume) {
                        MatherramPrimaryButton(
                            text = "Continuar importación",
                            enabled = isOnline,
                            onClick = onResumeImport,
                            accentStyle = true,
                            modifier = Modifier.testTag("bulk_import_resume_button"),
                        )
                    } else {
                        MatherramPrimaryButton(
                            text = "Cerrar",
                            onClick = onDismiss,
                            accentStyle = true,
                        )
                    }
                }
                else -> Unit
            }
        },
        dismissButton = {
            if (state is BulkImportWizardState.Mapping ||
                state is BulkImportWizardState.Preview ||
                (state is BulkImportWizardState.Error && state.canResume)
            ) {
                MatherramSecondaryButton(
                    text = if (state is BulkImportWizardState.Error) "Cerrar" else "Cancelar",
                    onClick = onDismiss,
                )
            }
        },
    )
}

@Composable
private fun ColumnSelectorDropdown(
    label: String,
    selectedText: String,
    options: List<Pair<Int, String>>,
    onSelect: (Int) -> Unit,
) {
    val ext = MatherramTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .border(1.dp, ext.borderStrong, MaterialTheme.shapes.small)
                    .clickable { expanded = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = selectedText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text("▼", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.widthIn(min = 280.dp),
            ) {
                options.forEach { (idx, text) ->
                    DropdownMenuItem(
                        text = { Text(text, style = MaterialTheme.typography.bodySmall) },
                        onClick = {
                            onSelect(idx)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun WizardMetric(
    label: String,
    value: Int,
    modifier: Modifier = Modifier,
    alert: Boolean = false,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .background(if (alert) ext.statusIncidentSurface else ext.surfaceSubtle)
            .padding(MatherramSpacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "$value",
            style = MatherramTheme.opTypography.tableNumber,
            color = if (alert) ext.statusIncident else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = ext.textSecondary,
        )
    }
}
