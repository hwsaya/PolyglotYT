# PolyglotYT

[English](README.md) | [简体中文](README_zh.md) | [日本語](README_ja.md) | [한국어](README_ko.md) | [Español](README_es.md) | [Français](README_fr.md) | [Deutsch](README_de.md) | [Русский](README_ru.md)

PolyglotYT es un módulo Xposed para la app de YouTube en Android. Ofrece una experiencia inmersiva de traducción bilingüe de subtítulos.

> Este es un fork personalizado de [Dr-TSNG/PolyglotYT](https://github.com/Dr-TSNG/PolyglotYT), centrado en una traducción de subtítulos más barata y fiable.

## Funciones

- Muestra traducciones bilingües para los subtítulos de YouTube.
- Admite tres modos de visualización de subtítulos: original sobre la traducción, traducción sobre el original y solo traducción.
- Detecta automáticamente el idioma de origen a partir del idioma de subtítulos seleccionado en YouTube.
- Añade una entrada de configuración de PolyglotYT en los ajustes de YouTube.
- Añade un interruptor rápido de traducción inmersiva junto al botón CC del reproductor.
- Admite los siguientes servicios de traducción:
  - Traducción de comentarios de YouTube (Google)
  - Traducción de Microsoft Edge (sin clave; respaldo opcional con Azure F0)
  - API compatible con OpenAI

## Funciones personalizadas

### Motor de traducción

- Traducción por lotes con contexto mediante API compatible con OpenAI, más una caché local SQLite (basada en huellas).
- La ruta urgente traduce el subtítulo visible de inmediato; la precarga en segundo plano completa el resto.
- Estadísticas de uso de tokens, presupuesto diario de tokens, ajustes preestablecidos de modelo, temperatura personalizada y glosario.

### Fiabilidad

- Las líneas que faltan en un lote se reintentan una vez como minilote antes de recurrir a reintentos línea por línea.
- Análisis tolerante del JSON devuelto por el modelo (formatos de número, objetos contenedores y matrices).
- Enfriamiento tras fallos y cancelación de solicitudes obsoletas por generación.

### Manejo de idiomas

- Lista de "Idiomas que no se traducen" (con solo `zh` se cubren todas las variantes del chino).
- Detección automática del idioma de origen cuando faltan los metadatos de la pista (por escritura y palabras vacías).
- Los vídeos en el mismo idioma que el idioma de destino dejan de traducirse automáticamente.
- Las pistas de subtítulos traducidas automáticamente se omiten cuando el idioma original está en la lista de omisión (p. ej., audio en chino con subtítulos automáticos en inglés).

### Reproducción

- Arrastrar la barra de progreso ya no genera solicitudes de traducción; la traducción se reanuda solo después de detenerse (~600 ms).

### Privacidad

- La exportación de la configuración elimina las claves API (la importación conserva las claves existentes).

## Versiones compatibles

- Android 9.0 y posteriores, SDK mínimo 28.
- Framework Xposed: compatible con libxposed API 101 y posteriores.
- YouTube: probado con la versión 21.31.525.
