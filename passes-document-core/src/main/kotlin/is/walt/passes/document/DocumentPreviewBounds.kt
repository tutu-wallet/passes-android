package `is`.walt.passes.document

/**
 * The box of the picture a host shows while it asks what to save, upright for a PDF and either way up for an image:
 * 12 MiB of pixels, inside the renderer's 4 MP cap. Never stored. Changing it is a deliberate, test-breaking edit.
 */
public object DocumentPreviewBounds {
    public const val SHORT_SIDE_PX: Int = 1536
    public const val LONG_SIDE_PX: Int = 2048
}
