<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — El IDE para abogados. Ordena el desorden. Vuelve a la ley." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  Los programadores llevan tiempo con su IDE: archivos, edición, búsqueda, versiones e IA en una sola ventana.<br>
  <strong>AI WorkDeck lleva esa infraestructura al trabajo legal y pesado en documentos</strong> — organizado por asunto, cada conclusión con su fuente, cada edición de la IA entregada como cambios controlados nativos de Word, y manejable desde Claude Code, Grok Build (antes Cursor) o Codex por MCP local.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="Descargar para escritorio" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="Star en GitHub" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="Pruébalo en tu navegador" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="Última versión"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="Estado del CI"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>Edición comunitaria gratuita · Windows / macOS · <a href="#try-it">Demo local: inicio de sesión automático, sin clave de modelo</a> · <a href="README.md">English</a> · <strong>Español</strong> · <a href="README.zh-CN.md">简体中文</a></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="Capturas reales, sin maquetas: Claude Code propone ediciones a un contrato de suministro por MCP, AI WorkDeck muestra la propuesta para revisión, y tras Accept el mismo .docx se abre en Microsoft Word con un cambio controlado firmado Claude Code · MCP." width="100%"></a>
  <br><sub>Capturas reales: Claude Code → AI WorkDeck → Microsoft Word. ▶ <a href="https://youtu.be/pr59V43kZFE">Demo de 45 segundos</a> · <a href="https://workdeck.ai/api/video?id=promo-en">Película de 2 minutos</a>. El asunto es ficticio.</sub>
</p>

<a id="quickstart"></a>

## Inicio rápido: Claude Code → redlines en Word

1. Instala la [aplicación de escritorio](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) (macOS / Windows) y abre una carpeta de asunto con tus `.docx`, o usa la disputa de suministro ficticia en [`demo/seed/en`](demo/seed/en).
2. En **Settings → External Tool Connections (MCP)**, pulsa **Turn on** bajo **Local MCP service** y copia el token (`awdm_...`) de inmediato: se muestra una sola vez, dentro de los bloques de config ya hechos.
3. Conecta Claude Code:

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

En Windows, Claude Code puede necesitar `cmd /c` delante de `npx` (`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`). También puedes pegar el comando de Claude Code que se muestra en Settings.

Medido con v0.95.0 (app de Windows, Claude Code en un Mac): la primera respuesta llegó en unos 12 segundos, incluida la primera descarga de `npx`. Luego pega un prompt:

| Prompt | Qué ocurre |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | Lee tus asuntos. No cambia nada. |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | Busca en todo el asunto y cita cada coincidencia. |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | Lee un documento y lo resume. |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | Saca fechas y obligaciones de las cartas. |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | Propone redlines. Esperan en AI WorkDeck tu Accept o Reject. |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | Redacta una cláusula como inserción controlada. |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | Revisa los términos definidos; no cambia nada si son coherentes. |

Cada prompt anterior se ejecutó en Claude Code contra el asunto de demo en 0.95.0. El agente solo propone. Una propuesta se muestra como insignia en el archivo y una barra arriba del documento abierto; el archivo cambia solo cuando pulsas **Accept and apply as tracked changes**. Word muestra cada edición como cambio controlado firmado `Claude Code · MCP`.

Cada propuesta queda ligada a la versión del archivo contra la que se hizo. Tras aceptar una, una propuesta más antigua del mismo archivo se muestra como **Outdated** y solo puede rechazarse; pide otra para tener una fresca.

## Por qué un IDE

**La caja de chat de IA es la línea de comandos de la era de la IA.** Un asunto grande significa cientos de documentos, meses de trabajo y varias personas. Los abogados, como los programadores, trabajan en texto — montones de archivos, borrador tras borrador, citas que comprobar por todas partes. Merecen su propia infraestructura también.

| Caja de chat | AI WorkDeck |
|---|---|
| Empezar de cero cada vez | El contexto vive con el asunto |
| Pegar los materiales, uno por uno | La IA lee el expediente y edita los documentos |
| Copiar las respuestas de vuelta, por piezas | Cada paso deja registro |

¿Solo una pregunta rápida? Cambia a modo chat. Para el argumento largo, lee [nuestra tesis →](WHY.md)

## Qué hace

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="Ediciones de la IA mostradas como cambios controlados nativos de Word en un contrato de suministro en inglés, cada una con botones Accept y Reject">
      <p><strong>La IA escribe cambios controlados nativos.</strong> Las ediciones se hacen dentro de un editor LibreOffice WASM embebido y se escriben como redlines precisos y reales <code>w:ins</code> / <code>w:del</code> — nunca sobrescribiendo el archivo en silencio.</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="Panel Review Sources enlazando conclusiones de un informe de riesgo de incumplimiento directamente con pasajes de los documentos del caso">
      <p><strong>Cada conclusión queda anclada a su fuente.</strong> Haz clic en una cita para caer en el pasaje que la apoya; anclas modificados u huérfanos se marcan automáticamente.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="Línea de tiempo de versiones con respaldo Git a la izquierda y comparación de contratos a nivel de cláusula en el editor">
      <p><strong>Historial con respaldo Git y comparación de documentos.</strong> Ramifica un contrato, inspecciona diferencias a nivel de cláusula y fusiona versiones con procedencia a nivel de párrafo en vez de <code>Final_v7_FINAL.docx</code>.</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="El marketplace dentro de la app listando Skills, plugins y servidores MCP">
      <p><strong>Se extiende con Skills, plugins y captura de campo.</strong> Instala paneles Web sandboxed, herramientas Java y Skills con un clic — o empareja el companion iOS para archivar fotos y grabaciones del sitio por fecha. Los listados de pago dan a sus autores el 70% de la venta como Créditos (<a href="https://workdeck.ai/en/legal/terms#marketplace">Términos del servicio, sección 6</a>).</p>
    </td>
  </tr>
</table>

<sub>Todas las capturas usan asuntos de demo ficticios. La interfaz se entrega en 20 idiomas.</sub>

## Cómo funciona la conexión MCP

AI WorkDeck ejecuta un servidor [Model Context Protocol](https://modelcontextprotocol.io) solo de loopback (`http://127.0.0.1:5269/mcp`). Tu agente lee el asunto y **propone** ediciones `.docx`; nunca escribe el archivo él mismo.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="Ejecución local de documentos MCP: los clientes MCP proponen revisiones estructuradas a AI WorkDeck, que valida coincidencias únicas y encola ediciones para Accept/Reject humano como cambios controlados nativos de Word." width="100%">
  </picture>
</p>

Los clientes que hablan HTTP pueden saltarse el bridge: `claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"`. Las configs de Grok Build (antes Cursor), Codex, Windsurf, Zed, Cline y Claude Desktop están en la [guía del servidor MCP →](docs/mcp-server.md)

## Tutoriales en vídeo

Dos minutos, una tarea — 19 episodios cortos en el [sitio web](https://workdeck.ai/en/videos). Los tutoriales están en chino por ahora.

<table>
  <tr>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-start-02.webp" alt="Tutorial: Con tantas apps de chat de IA, ¿por qué un espacio de trabajo?"></a><br><sub>¿Por qué un espacio de trabajo?</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-04.webp" alt="Tutorial: Enlazar pruebas a la demanda"></a><br><sub>Enlazar pruebas a la demanda</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-09.webp" alt="Tutorial: Ocultar datos de las partes antes de que la IA edite un escrito"></a><br><sub>Ocultar datos de las partes antes de que la IA edite</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-team-01.webp" alt="Tutorial: ¿Quién del equipo está ocupado? Visto de un vistazo"></a><br><sub>¿Quién del equipo está ocupado?</sub></td>
  </tr>
</table>

<a id="quick-start"></a>

## Pruébalo

**Demo local autenticada (sin clave de modelo ni inicio de sesión manual).** Con Docker en marcha, JDK 21, Maven 3, Node 20+ y Chrome/Edge instalados, ejecuta desde un checkout de fuentes:

```bash
./scripts/quickstart.sh
```

El comando crea una cuenta de demo aislada y abre automáticamente cuatro documentos de caso ficticios en un perfil de navegador dedicado. La demo Docker anónima se retira; los volúmenes existentes se conservan. Una entrada Docker autenticada está prevista para 0.95.1. Ver [primeros pasos](docs/getting-started.md).

- **Úsalo:** [versiones macOS / Windows](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) · [pruébalo en el navegador](https://workdeck.ai/web?lang=en) · [sitio web](https://workdeck.ai/en).
- **Ejecuta desde fuentes:** [Primeros pasos](docs/getting-started.md) · [Arquitectura](docs/architecture.md). El stack de contribución usa JDK 21, Maven, Node/npm y PostgreSQL; los sidecars opcionales tienen requisitos adicionales.
- **Lee las notas de ingeniería:** [Ejecutar LibreOffice WASM en Electron y redlines LLM precisos](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md).
- **Conoce las rutas de datos:** la edición de escritorio usa almacenamiento local por defecto; los modelos en la nube, los servicios de plataforma, los add-ins hospedados y la sync tienen rutas de datos distintas. El self-hosting requiere configuración y verificación específica del despliegue. Ver [Privacidad y flujos de datos del servicio](legal/PRIVACY.md) y [Seguridad, egreso de red y auditoría de archivo a prueba de manipulación](docs/security-and-network-audit.md).

<a id="what-you-can-inspect-today"></a>

## Construye con nosotros

El repositorio contiene la app de escritorio, el workbench, el backend de agente, la integración del editor de documentos y el runtime de plugins. Los cimientos se mapean a código que puedes leer:

| Cimiento | Dónde mirar |
|---|---|
| Ediciones de agente nativas de documento, cambios controlados precisos y checkpoints en LibreOffice WASM embebido | [Análisis de ingeniería](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md) · [Primitivas del editor](docs/AI_EDITOR_PRIMITIVES.md) · [Bridge del editor](frontend/src/zetaoffice/) |
| Ejecución local de documentos MCP (`propose_revision`) y bridge stdio sin dependencias | [Inicio rápido del servidor MCP](docs/mcp-server.md) · [bridge stdio](tools/mcp-stdio-bridge/) |
| Enlaces de fuente con detección de cambio de ancla; interfaz de proveedor de evidencia enchufable | [Contrato de evidencia](docs/EVIDENCE_CONTRACT.md) · [Ejemplo de proveedor](examples/hello-evidence-plugin/) |
| Historial con respaldo Git, merge de documentos a tres bandas, procedencia a nivel de párrafo, archivos de asunto a prueba de manipulación | [Motor de versiones](backend/src/main/java/com/checkba/version/) · [Verificador CLI](scripts/verify-matter-export.mjs) · [Seguridad y auditoría de red](docs/security-and-network-audit.md) |
| Paneles Web, herramientas Java, plantillas declarativas y Skills reutilizables | [Guía de plugins](docs/plugin-guide.md) · [SDK](sdk/plugin-sdk/) · [Spec de Skill](docs/SKILL_SPEC.md) · [Skills de la comunidad (MIT)](https://github.com/AI-WorkDeck/aiworkdeck-skills) · [Ejemplos](examples/) |
| Workflows y puntos de entrada integrados | [Skills](backend/skills/) · [Visualización litigiosa](litviz/) · [Escritorio](desktop/) · [Add-in Office/WPS](office-addin/) |

**Construye un plugin.** Empieza con el [plugin web mínimo](examples/hello-web-plugin/) (HTML y JavaScript planos, sin paso de build; [inicio rápido en inglés](examples/hello-web-plugin/README.en.md)) o el [plugin declarativo](examples/hello-declarative-plugin/), o deja que un agente te acompañe con el [recorrido para desarrolladores](docs/plugin-developer-journey.md). Los plugins web corren en un iframe sandboxed detrás de un bridge con permisos comprobados; los plugins Java corren en el proceso del backend y deben ser de confianza. El programa de desarrolladores no tiene cuota de solicitud por ahora; la revisión básica de perfil no es certificación de identidad, y cada versión de plugin pasa revisión y firma separadas. La [guía de plugins](docs/plugin-guide.md) explica los límites y el proceso de publicación; el contrato completo es la [spec de plugin](docs/PLUGIN_SPEC.md) (plugins web en [§8](docs/PLUGIN_SPEC.md#8-web-插件v23), SPI del host en [§11](docs/PLUGIN_SPEC.md#11-宿主-spiplugin-apiv24)).

<a id="contributing"></a>

**Contribuye.** Un caso pequeño y reproducible es especialmente valioso: un documento que pierde formato, un enlace de fuente que ya no resuelve, una edición que no sobrevive al ida y vuelta, o un paso de instalación poco claro. Usa materiales sintéticos o redactados, y discute los cambios grandes primero en un [issue](https://github.com/AI-WorkDeck/aiworkdeck/issues). Lee la [guía de contribución](.github/CONTRIBUTING.md). Las contribuciones de código requieren un [CLA](legal/CLA.md) de una sola vez; los contribuidores retienen el copyright y otorgan al steward derechos de doble licencia. Los cambios sustanciales de API usan el [proceso RFC](GOVERNANCE.md#rfc-process); el [modelo de gobernanza](GOVERNANCE.md), los [mantenedores](MAINTAINERS.md) y el [directorio de contribuidores](https://workdeck.ai/en/contributors) son públicos; ahí se nombran los contribuidores de código mergeado y los autores publicados del marketplace. Los autores de plugins y Skills pueden publicar por el marketplace ([China](https://workdeck.ai/zh/plugins) · [Internacional](https://www.workdeck.ai/en/plugins)) bajo los [términos del marketplace](legal/MARKETPLACE-TERMS.md); las tareas financiadas siguen la [política de bounties](BOUNTIES.md), con disponibilidad e importes fijados por issue.

<a id="roadmap"></a>

**Roadmap** — direcciones de contribución, no compromisos de versión con fecha: trabajo fiable de documentos en maquetaciones complejas, documentos largos, cambios controlados y undo; enlaces de fuente que sobreviven a las ediciones; un camino más corto para constructores (demo local limpia, docs de self-hosting, más ejemplos); y workflows profesionales repetibles empaquetados como Skills. Trae un caso de uso a [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions).

## Acerca de

AI WorkDeck es una exploración de código abierto arraigada en el trabajo legal cotidiano, desarrollada fuera de horario laboral con apoyo de equipo y feedback de colegas. Su iniciador, Zewei Han, es abogado en ejercicio y socio de Beijing Redsunny Law. Trabajó antes en King & Wood, donde apoyó proyectos del equipo de legal technology de la firma, y coautor de 《大模型时代的法律科技》 (sobre legal technology en la era de los grandes modelos). Contacto: [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com).

## Licencia y stewardship

El steward es **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. La misma entidad opera las ofertas nacional e internacional. La licencia comercial cubre el código del steward; los componentes de terceros mantienen sus propios términos. Ver [AGPL-3.0-or-later](legal/LICENSE), [licencia comercial](legal/COMMERCIAL-LICENSE.md), [componentes de terceros](legal/THIRD-PARTY-COMPONENTS.md) y [marcas](legal/TRADEMARKS.md).

<a id="community-fund"></a>

La política existente del steward asigna el **20% del ingreso neto de licencias comerciales** a un fondo comunitario para bounties, subvenciones de creación de Skills y eventos comunitarios. Es una política pública que puede ajustarse prospectivamente, no un derecho contractual individual. Los roles de gobernanza llevan autoridad técnica; los términos económicos se fijan por separado en la [política de bounties](BOUNTIES.md) y los [términos del marketplace](legal/MARKETPLACE-TERMS.md).

Para necesidades de licencia fuera de AGPL, contacta a [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com); la [licencia comercial](legal/COMMERCIAL-LICENSE.md) fija los términos aplicables.