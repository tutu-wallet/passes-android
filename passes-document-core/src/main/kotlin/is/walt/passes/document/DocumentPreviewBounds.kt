package `is`.walt.passes.document

/**
 * The box, either way up, of the picture a host shows while it asks what to save: 12 MiB of pixels at most, inside
 * the renderer's 4 MP cap. It is never stored. Changing it is a deliberate, test-breaking edit.
 */
public object DocumentPreviewBounds {
    public const val SHORT_SIDE_PX: Int = 1536
    public const val LONG_SIDE_PX: Int = 2048
}
