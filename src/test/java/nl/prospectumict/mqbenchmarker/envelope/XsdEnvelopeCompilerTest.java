/*
 * Copyright 2026 Prospectum-ICT B.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nl.prospectumict.mqbenchmarker.envelope;

import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope.JmsProperty;
import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope.RenderedEnvelope;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.FieldRule;
import org.junit.jupiter.api.Test;

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class XsdEnvelopeCompilerTest {

    private static final String ENTERPRISE_ENVELOPE_XSD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
                       xmlns="urn:mqbench:schema:enterprise-envelope:1.0"
                       targetNamespace="urn:mqbench:schema:enterprise-envelope:1.0"
                       elementFormDefault="qualified"
                       attributeFormDefault="unqualified">
              <xs:element name="Message">
                <xs:complexType>
                  <xs:sequence>
                    <xs:element name="Header">
                      <xs:complexType>
                        <xs:sequence>
                          <xs:element name="MessageId" type="xs:string"/>
                          <xs:element name="ConversationId" type="xs:string"/>
                          <xs:element name="ReferenceMessageId" type="xs:string" minOccurs="0"/>
                          <xs:element name="Operation" type="xs:string"/>
                          <xs:element name="Version" type="xs:positiveInteger"/>
                          <xs:element name="Sender" type="xs:string"/>
                          <xs:element name="Receiver" type="xs:string"/>
                          <xs:element name="DestinationAddress" type="xs:string"/>
                          <xs:element name="AllowDuplicate" type="xs:boolean" minOccurs="0"/>
                          <xs:element name="Checksum" type="xs:string" minOccurs="0"/>
                          <xs:element name="CreatedAt" type="xs:dateTime"/>
                          <xs:element name="ProcessedAt" type="xs:dateTime" minOccurs="0"/>
                          <xs:element name="Actor" type="xs:string" minOccurs="0"/>
                          <xs:element name="Attributes" minOccurs="0">
                            <xs:complexType>
                              <xs:sequence>
                                <xs:element name="Attribute" maxOccurs="unbounded">
                                  <xs:complexType>
                                    <xs:sequence>
                                      <xs:element name="Name" type="xs:string"/>
                                      <xs:element name="Value" type="xs:string"/>
                                    </xs:sequence>
                                  </xs:complexType>
                                </xs:element>
                              </xs:sequence>
                            </xs:complexType>
                          </xs:element>
                        </xs:sequence>
                      </xs:complexType>
                    </xs:element>
                    <xs:element name="Body" type="xs:string" minOccurs="0"/>
                    <xs:element name="Attachments" minOccurs="0">
                      <xs:complexType>
                        <xs:sequence>
                          <xs:element name="Attachment" maxOccurs="unbounded">
                            <xs:complexType>
                              <xs:sequence>
                                <xs:element name="FileName" type="xs:string"/>
                                <xs:element name="LocationUri" type="xs:string"/>
                                <xs:element name="MediaType" type="xs:string"/>
                                <xs:element name="OriginalLocationUri" type="xs:string" minOccurs="0"/>
                              </xs:sequence>
                            </xs:complexType>
                          </xs:element>
                        </xs:sequence>
                      </xs:complexType>
                    </xs:element>
                    <xs:element name="ProcessingStatus" minOccurs="0">
                      <xs:complexType>
                        <xs:sequence>
                          <xs:element name="Code" type="xs:string"/>
                          <xs:element name="Description" type="xs:string" minOccurs="0"/>
                          <xs:element name="Details" type="xs:string" minOccurs="0"/>
                        </xs:sequence>
                      </xs:complexType>
                    </xs:element>
                  </xs:sequence>
                </xs:complexType>
              </xs:element>
            </xs:schema>
            """;

    private static final String NAMED_TYPES_ORDER_XSD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
                       xmlns:tns="urn:mqbench:schema:order:1.0"
                       targetNamespace="urn:mqbench:schema:order:1.0"
                       elementFormDefault="unqualified">

              <xs:simpleType name="PriorityType">
                <xs:restriction base="xs:string">
                  <xs:enumeration value="NORMAL"/>
                  <xs:enumeration value="HIGH"/>
                  <xs:enumeration value="CRITICAL"/>
                </xs:restriction>
              </xs:simpleType>

              <xs:simpleType name="CurrencyType">
                <xs:restriction base="xs:string">
                  <xs:enumeration value="EUR"/>
                  <xs:enumeration value="USD"/>
                </xs:restriction>
              </xs:simpleType>

              <xs:complexType name="MoneyType">
                <xs:simpleContent>
                  <xs:extension base="xs:decimal">
                    <xs:attribute name="currency" type="tns:CurrencyType" use="required"/>
                  </xs:extension>
                </xs:simpleContent>
              </xs:complexType>

              <xs:complexType name="OrderRequestType">
                <xs:sequence>
                  <xs:element name="OrderId" type="xs:string"/>
                  <xs:element name="Priority" type="tns:PriorityType"/>
                  <xs:element name="TotalAmount" type="tns:MoneyType"/>
                  <xs:element name="Payload" type="xs:string" minOccurs="0"/>
                </xs:sequence>
                <xs:attribute name="schemaVersion" type="xs:int" use="required"/>
              </xs:complexType>

              <xs:element name="OrderRequest" type="tns:OrderRequestType"/>
            </xs:schema>
            """;

    private final XsdEnvelopeParser parser = new XsdEnvelopeParser();

    @Test
    void defaultConfigProducesStrictXsdValidEnterpriseEnvelope() throws Exception {
        XsdSchemaDescriptor schema = parser.parse(ENTERPRISE_ENVELOPE_XSD);
        XmlEnvelopeConfig defaults = parser.buildDefaultConfig(schema, ENTERPRISE_ENVELOPE_XSD);

        CompiledXmlEnvelope compiled = CompiledXmlEnvelope.compile(schema, defaults, "run-fixed-123", 2048);
        RenderedEnvelope rendered = compiled.render("benchmark.routing.q.1");

        assertValidAgainstXsd(ENTERPRISE_ENVELOPE_XSD, rendered.xmlPayload());
        assertTrue(rendered.xmlPayload().contains("<ConversationId>run-fixed-123</ConversationId>"));
        assertTrue(rendered.xmlPayload().contains("<DestinationAddress>benchmark.routing.q.1</DestinationAddress>"));
        assertFalse(rendered.xmlPayload().contains("<Attributes>"), "Optional empty container must be omitted");
        assertFalse(rendered.xmlPayload().contains("<ProcessingStatus>"), "Optional empty status block must be omitted");

        int actualBytes = rendered.toUtf8Bytes().length;
        assertTrue(actualBytes >= 2036 && actualBytes <= 2060,
                "Expected ~2048 UTF-8 bytes, got " + actualBytes);
    }

    @Test
    void supportsCustomFieldsRepeatingAttributesEscapingAndJmsPropertyMirroring() throws Exception {
        XsdSchemaDescriptor schema = parser.parse(ENTERPRISE_ENVELOPE_XSD);
        XmlEnvelopeConfig custom = parser.buildDefaultConfig(schema, ENTERPRISE_ENVELOPE_XSD)
                .withRules(List.of(
                        FieldRule.mirrored("/Message/Header/MessageId", "{{uuid}}", "MessageId"),
                        FieldRule.mirrored("/Message/Header/Sender", "Portal & Gateway", "SenderApp"),
                        FieldRule.mirrored("/Message/Header/Receiver", "BillingService", "TargetService"),
                        FieldRule.enabled("/Message/Header/Operation", "SubmitInvoice-{{seq}}"),
                        FieldRule.enabled("/Message/Header/AllowDuplicate", "true"),
                        FieldRule.enabled("/Message/Header/Attributes/Attribute[0]/Name", "environment"),
                        FieldRule.enabled("/Message/Header/Attributes/Attribute[0]/Value", "acceptance"),
                        FieldRule.enabled("/Message/Header/Attributes/Attribute[1]/Name", "region"),
                        FieldRule.enabled("/Message/Header/Attributes/Attribute[1]/Value", "eu-west-1"),
                        FieldRule.enabled("/Message/ProcessingStatus/Code", "RECEIVED")
                ));

        CompiledXmlEnvelope compiled = CompiledXmlEnvelope.compile(schema, custom, "corr-001", 1024);
        RenderedEnvelope msg1 = compiled.render("camel.ingress.q");
        RenderedEnvelope msg2 = compiled.render("camel.ingress.q");

        assertValidAgainstXsd(ENTERPRISE_ENVELOPE_XSD, msg1.xmlPayload());
        assertValidAgainstXsd(ENTERPRISE_ENVELOPE_XSD, msg2.xmlPayload());

        assertTrue(msg1.xmlPayload().contains("<Operation>SubmitInvoice-1</Operation>"));
        assertTrue(msg2.xmlPayload().contains("<Operation>SubmitInvoice-2</Operation>"));
        assertTrue(msg1.xmlPayload().contains("<Sender>Portal &amp; Gateway</Sender>"));
        assertTrue(msg1.xmlPayload().contains("<Attribute><Name>environment</Name><Value>acceptance</Value></Attribute>"));
        assertTrue(msg1.xmlPayload().contains("<Attribute><Name>region</Name><Value>eu-west-1</Value></Attribute>"));
        assertTrue(msg1.xmlPayload().contains("<ProcessingStatus><Code>RECEIVED</Code></ProcessingStatus>"));

        Map<String, String> jmsProps = new LinkedHashMap<>();
        for (JmsProperty prop : msg1.jmsProperties()) {
            jmsProps.put(prop.name(), prop.value());
        }
        assertEquals("Portal & Gateway", jmsProps.get("SenderApp"));
        assertEquals("BillingService", jmsProps.get("TargetService"));
        String mirroredUuid = jmsProps.get("MessageId");
        assertNotNull(UUID.fromString(mirroredUuid));
        assertTrue(msg1.xmlPayload().contains("<MessageId>" + mirroredUuid + "</MessageId>"),
                "Mirrored JMS MessageId must equal the UUID inside the XML envelope");
    }

    @Test
    void supportsNamedTypesEnumerationsAttributesAndUnqualifiedLocalElements() throws Exception {
        XsdSchemaDescriptor schema = parser.parse(NAMED_TYPES_ORDER_XSD);
        XmlEnvelopeConfig config = parser.buildDefaultConfig(schema, NAMED_TYPES_ORDER_XSD);

        CompiledXmlEnvelope compiled = CompiledXmlEnvelope.compile(schema, config, "run-order-1", 512);
        RenderedEnvelope rendered = compiled.render("orders.inbound");

        assertValidAgainstXsd(NAMED_TYPES_ORDER_XSD, rendered.xmlPayload());
        assertTrue(rendered.xmlPayload().contains("<Priority>NORMAL</Priority>"));
        assertTrue(rendered.xmlPayload().contains("<TotalAmount currency=\"EUR\">1</TotalAmount>"));
    }

    @Test
    void rejectsXxeDoctypePayloads() {
        String maliciousXsd = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE xs:schema [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Leak" type="xs:string" default="&xxe;"/>
                </xs:schema>
                """;

        assertThrows(IllegalArgumentException.class, () -> parser.parse(maliciousXsd));
    }

    private static void assertValidAgainstXsd(String xsdContent, String xmlContent) throws Exception {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        Schema schema = factory.newSchema(new StreamSource(new StringReader(xsdContent)));
        Validator validator = schema.newValidator();
        validator.validate(new StreamSource(new StringReader(xmlContent)));
    }
}
