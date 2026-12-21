package com.example

import com.example.data.import.CfdiXmlParser
import com.example.domain.model.InvoiceSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CfdiXmlParserTest {

    @Test
    fun `parses CFDI 4_0 XML invoice extracting header, UUID, NoIdentificacion, and items without using SAT ClaveProdServ as SKU`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <cfdi:Comprobante xmlns:cfdi="http://www.sat.gob.mx/cfd/4" xmlns:tfd="http://www.sat.gob.mx/TimbreFiscalDigital" Serie="FAC" Folio="9821" Fecha="2026-12-10T10:15:00">
              <cfdi:Emisor Rfc="TRUP900101ABC" Nombre="HERRAMIENTAS NACIONALES SA DE CV" />
              <cfdi:Conceptos>
                <cfdi:Concepto ClaveProdServ="27111701" NoIdentificacion="LL-19M" Cantidad="12.00" Unidad="Pieza" Descripcion="LLAVE COMBINADA 19MM" />
                <cfdi:Concepto ClaveProdServ="78101800" NoIdentificacion="" Cantidad="1" ClaveUnidad="E48" Descripcion="FLETE LOCAL DE ENTREGA" />
              </cfdi:Conceptos>
              <cfdi:Complemento>
                <tfd:TimbreFiscalDigital UUID="123E4567-E89B-12D3-A456-426614174000" />
              </cfdi:Complemento>
            </cfdi:Comprobante>
        """.trimIndent()

        val draft = CfdiXmlParser.parseBytes("FAC-9821.xml", xml.toByteArray()).getOrThrow()
        assertEquals("FAC-9821", draft.folio)
        assertEquals("HERRAMIENTAS NACIONALES SA DE CV", draft.supplierName)
        assertEquals("TRUP900101ABC", draft.supplierRfc)
        assertEquals("123E4567-E89B-12D3-A456-426614174000", draft.fiscalUuid)
        assertEquals(InvoiceSourceType.XML_CFDI, draft.sourceType)
        assertEquals(2, draft.items.size)

        val first = draft.items[0]
        assertEquals("LL-19M", first.productCode)
        assertEquals("27111701", first.satClaveProdServ)
        assertEquals(12, first.expectedQuantity)

        val second = draft.items[1]
        assertEquals("", second.productCode)
        assertTrue(second.doubtfulData)
    }

    @Test
    fun `extracts candidate SKU from description when NoIdentificacion is blank and never substitutes SAT ClaveProdServ`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <cfdi:Comprobante xmlns:cfdi="http://www.sat.gob.mx/cfd/4" Serie="B" Folio="104" Fecha="2026-12-11T08:00:00">
              <cfdi:Emisor Rfc="FERRE850202XYZ" Nombre="FERRETERA DEL CENTRO SA" />
              <cfdi:Conceptos>
                <cfdi:Concepto ClaveProdServ="31161500" NoIdentificacion="" Cantidad="5" Unidad="CAJA" Descripcion="SKU 00412-MX TORNILLO HEXAGONAL 1/2 X 2 PULG" />
              </cfdi:Conceptos>
            </cfdi:Comprobante>
        """.trimIndent()

        val draft = CfdiXmlParser.parseBytes("B-104.xml", xml.toByteArray()).getOrThrow()
        assertEquals(1, draft.items.size)
        val item = draft.items.first()
        assertEquals("", item.productCode)
        assertEquals("31161500", item.satClaveProdServ)
        assertTrue(item.alternativeCodes.contains("00412-MX"))
        assertTrue(item.alternativeCodes.none { it == "31161500" })
    }
}
