# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT es un módulo Xposed para la app de YouTube en Android que añade traducción inmersiva de subtítulos bilingües. Trae tu propia API compatible con OpenAI y los subtítulos se traducen por lotes con contexto, se guardan en caché local y se mantienen alineados línea a línea.

> Este es un fork personalizado de [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), centrado en una traducción de subtítulos más barata y fiable.

## Aspectos destacados

- **Subtítulos bilingües** en tres modos: original arriba, traducción arriba o solo traducción
- **Traducción por lotes** con el contexto de las líneas vecinas, para que pronombres y terminología se mantengan coherentes entre fragmentos de subtítulos
- **Control de alineación**: los resultados de lote desalineados se descartan en lugar de mostrarse o guardarse en caché
- **Tamaño de lote adaptativo**: los fallos lo reducen y los aciertos lo vuelven a subir
- **Caché local SQLite**: volver a ver un vídeo no paga dos veces las mismas líneas
- **Control de Token**: estadísticas de uso, tasa de aciertos de la caché de prefijos y un presupuesto diario de Token opcional

## Motor de traducción

- API compatible con OpenAI y preajustes de modelo dinámicos: añade, renombra, sobrescribe o elimina preajustes, cada uno con su propio endpoint, modelo, temperature y opciones de razonamiento
- Prompt de sistema, prompt por lotes y glosario personalizables para fijar nombres y terminología
- La vía urgente traduce al instante el subtítulo visible mientras la precarga en segundo plano completa el resto
- Tamaño de lote configurable (incluidas opciones de 6 y 8 líneas), profundidad de precarga, tiempo de espera y reintentos
- También admite traducción de comentarios de YouTube (Google) y traducción de Microsoft Edge (sin clave; alternativa opcional con Azure F0)

## Alineación de subtítulos

Las líneas de subtítulos de YouTube son fragmentos arbitrarios, no frases, y los modelos pequeños tienden a fusionarlos en frases naturales, lo que adelanta la traducción respecto al original. PolyglotYT se defiende por capas:

- Las traducciones se vinculan a su línea correspondiente, no se adivinan por solapamiento de fragmentos
- Un lote con líneas ausentes, vacías, fusionadas, o con traducciones vecinas que se duplican cuando los originales no lo hacen, se descarta entero y nada de él se guarda en caché
- Tras un descarte, el tamaño de lote baja según el lote fallido y la recuperación se divide en consecuencia (por ejemplo, 15 líneas se recuperan como 10+5), en lugar de pasar de inmediato a traducir línea a línea
- El tamaño de lote solo vuelve a subir tras cuatro lotes completos consecutivos con éxito, evitando oscilaciones
- Los límites de lote prefieren finales de frase y pausas, y no se envía contexto posterior, para que el modelo no pueda tomar prestado del lote siguiente y traducir por adelantado
- Las colas de recuperación de tres líneas o menos se tratan línea a línea

## Eficiencia de Token

- Ventanas de traducción más grandes y un prompt por lotes más ligero reducen el coste fijo por línea
- Las colas cortas van línea a línea en lugar de pagar el coste fijo del prompt en lotes diminutos
- Las líneas ya en el idioma destino se saltan antes de enviar cualquier solicitud
- Arrastrar la barra de progreso no genera solicitudes; la traducción se reanuda tras asentarse (~600 ms)
- Las solicitudes obsoletas de vídeos o posiciones anteriores se cancelan por generación, y los fallos entran en enfriamiento en lugar de reintentar en bucle

## Gestión de idiomas

- Lista de «idiomas a omitir»: un simple `zh` cubre todas las variantes del chino
- El idioma de origen se lee de los metadatos de la pista de subtítulos, con detección automática (por escritura y palabras vacías) cuando faltan
- Los vídeos ya en el idioma destino dejan de traducirse automáticamente
- Las pistas de subtítulos traducidas automáticamente se omiten cuando el idioma original está en la lista de omisión, por ejemplo audio en chino con una pista automática en inglés

## Visualización y ajustes

- Diseño de subtítulos centrado opcional con márgenes laterales ajustables
- Menú rápido al mantener pulsado en el reproductor, además de un interruptor rápido junto al botón CC
- Los cambios de estilo se aplican al instante, sin reiniciar la reproducción
- Los ajustes están organizados por categorías dentro de los ajustes de YouTube, con estadísticas de caché y uso y diagnósticos

## Privacidad

- La exportación de configuración elimina las claves API; la importación conserva las tuyas
- La caché de traducción y los registros permanecen en el dispositivo, y las claves API se ocultan en los registros

## Instalación

- Android 9.0 o posterior (SDK mínimo 28)
- Framework Xposed compatible con libxposed API 101 o posterior, como LSPosed
- Probado con YouTube 21.31.525
- Instala el APK, activa el módulo en LSPosed y configura tu endpoint y clave API en los ajustes del módulo dentro de YouTube

Si vienes de una compilación firmada con otra clave, desinstala primero y exporta antes tu configuración, ya que al desinstalar se pierden ajustes y caché.
