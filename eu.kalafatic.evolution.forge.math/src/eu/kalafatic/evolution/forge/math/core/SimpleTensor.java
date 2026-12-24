package eu.kalafatic.evolution.forge.math.core;

import eu.kalafatic.evolution.forge.math.api.Tensor;

public class SimpleTensor implements Tensor {
    private final long[] shape;
    private final float[] data;
    private final float[] grad;
    private final int rank;
    private final long size;

    public SimpleTensor(long... shape) {
        this.shape = validateShape(shape);
        this.rank = shape.length;
        long totalSize = 1;
        for (long dim : shape) {
            totalSize *= dim;
        }
        if (totalSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Tensor size exceeds supported maximum (" + Integer.MAX_VALUE + " elements): " + totalSize);
        }
        this.size = totalSize;
        this.data = new float[(int) size];
        this.grad = new float[(int) size];
    }

    public SimpleTensor(long[] shape, float[] data) {
        this.shape = validateShape(shape);
        this.rank = shape.length;
        this.data = data;
        this.size = data.length;
        validateDataMatchesShape(data, shape);
        this.grad = new float[(int) size];
    }

    public SimpleTensor(long[] shape, float[] data, float[] grad) {
        this.shape = validateShape(shape);
        this.rank = shape.length;
        this.data = data;
        this.grad = grad;
        this.size = data.length;
        validateDataMatchesShape(data, shape);
        if (grad.length != data.length) {
            throw new IllegalArgumentException("Gradient array length (" + grad.length + ") must match data length (" + data.length + ")");
        }
    }

    private SimpleTensor(long[] shape, float[] data, boolean allocateGrad) {
        this.shape = validateShape(shape);
        this.rank = shape.length;
        this.data = data;
        this.size = data.length;
        validateDataMatchesShape(data, shape);
        this.grad = allocateGrad ? new float[(int) size] : null;
    }

    /**
     * Creates a data-only tensor without a parallel gradient buffer. Used for
     * forward/intermediate and gradient-flow tensors whose gradient storage is never
     * consumed (only model parameter tensors need gradient accumulation buffers). This
     * avoids allocating a second full float[] for every tensor operation/intermediate.
     */
    public static SimpleTensor dataOnly(long[] shape, float[] data) {
        return new SimpleTensor(shape, data, false);
    }

    /** Creates a zero-filled data-only tensor with the requested shape. */
    public static SimpleTensor dataOnly(long... shape) {
        long[] validated = validateShape(shape);
        long totalSize = 1;
        for (long dim : validated) totalSize *= dim;
        if (totalSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Tensor size exceeds supported maximum (" + Integer.MAX_VALUE + " elements): " + totalSize);
        }
        return new SimpleTensor(validated, new float[(int) totalSize], false);
    }

    private static long[] validateShape(long[] shape) {
        if (shape == null || shape.length == 0) {
            throw new IllegalArgumentException("Tensor shape must have at least one dimension");
        }
        for (long dim : shape) {
            if (dim <= 0) {
                throw new IllegalArgumentException("Tensor dimensions must be positive, found: " + java.util.Arrays.toString(shape));
            }
        }
        return shape;
    }

    private static void validateDataMatchesShape(float[] data, long[] shape) {
        long totalSize = 1;
        for (long dim : shape) {
            totalSize *= dim;
        }
        if (data.length != totalSize) {
            throw new IllegalArgumentException("Data length (" + data.length + ") does not match shape product (" + totalSize + ") for shape " + java.util.Arrays.toString(shape));
        }
    }

    @Override
    public float[] getGrad() {
        return grad;
    }

    @Override
    public void zeroGrad() {
        if (grad != null) {
            java.util.Arrays.fill(grad, 0.0f);
        }
    }

    @Override
    public Tensor exp() {
        float[] resultData = new float[(int) size];
        for (int i = 0; i < size; i++) {
            resultData[i] = (float) Math.exp(data[i]);
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor log() {
        float[] resultData = new float[(int) size];
        for (int i = 0; i < size; i++) {
            resultData[i] = (float) Math.log(data[i]);
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor sqrt() {
        float[] resultData = new float[(int) size];
        for (int i = 0; i < size; i++) {
            resultData[i] = (float) Math.sqrt(data[i]);
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor pow(float exponent) {
        float[] resultData = new float[(int) size];
        for (int i = 0; i < size; i++) {
            resultData[i] = (float) Math.pow(data[i], exponent);
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public float sum() {
        float total = 0;
        for (float val : data) {
            total += val;
        }
        return total;
    }

    @Override
    public Tensor softmax() {
        float[] resultData = new float[(int) size];
        if (rank == 1) {
            float max = Float.NEGATIVE_INFINITY;
            for (float val : data) if (val > max) max = val;
            float sum = 0;
            for (int i = 0; i < size; i++) {
                resultData[i] = (float) Math.exp(data[i] - max);
                sum += resultData[i];
            }
            for (int i = 0; i < size; i++) resultData[i] /= sum;
        } else if (rank == 2) {
            int rows = (int) shape[0];
            int cols = (int) shape[1];
            for (int r = 0; r < rows; r++) {
                float max = Float.NEGATIVE_INFINITY;
                for (int c = 0; c < cols; c++) {
                    float val = data[r * cols + c];
                    if (val > max) max = val;
                }
                float sum = 0;
                for (int c = 0; c < cols; c++) {
                    resultData[r * cols + c] = (float) Math.exp(data[r * cols + c] - max);
                    sum += resultData[r * cols + c];
                }
                for (int c = 0; c < cols; c++) resultData[r * cols + c] /= sum;
            }
        } else {
            throw new UnsupportedOperationException("Softmax only supported for rank 1 or 2");
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor layerNorm() {
        float[] resultData = new float[(int) size];
        if (rank == 2) {
            int rows = (int) shape[0];
            int cols = (int) shape[1];
            float eps = 1e-5f;
            for (int r = 0; r < rows; r++) {
                float mean = 0;
                for (int c = 0; c < cols; c++) mean += data[r * cols + c];
                mean /= cols;
                float var = 0;
                for (int c = 0; c < cols; c++) {
                    float diff = data[r * cols + c] - mean;
                    var += diff * diff;
                }
                var /= cols;
                float std = (float) Math.sqrt(var + eps);
                for (int c = 0; c < cols; c++) {
                    resultData[r * cols + c] = (data[r * cols + c] - mean) / std;
                }
            }
        } else {
            throw new UnsupportedOperationException("LayerNorm only supported for rank 2");
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public long[] getShape() {
        return shape;
    }

    @Override
    public float[] getData() {
        return data;
    }

    @Override
    public float getValue(long... indices) {
        return data[getFlatIndex(indices)];
    }

    @Override
    public void setValue(float value, long... indices) {
        data[getFlatIndex(indices)] = value;
    }

    private int getFlatIndex(long... indices) {
        if (indices == null || indices.length != rank) {
            throw new IllegalArgumentException("Expected " + rank + " indices, got " + (indices == null ? 0 : indices.length));
        }
        int index = 0;
        int multiplier = 1;
        for (int i = rank - 1; i >= 0; i--) {
            long idx = indices[i];
            if (idx < 0 || idx >= shape[i]) {
                throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for dimension " + i + " (size " + shape[i] + "), full indices: " + java.util.Arrays.toString(indices));
            }
            index += idx * multiplier;
            multiplier *= shape[i];
        }
        return index;
    }

    private void validateElementwiseShape(Tensor other) {
        long[] otherShape = other.getShape();
        if (otherShape.length != rank) {
            throw new IllegalArgumentException("Elementwise operation requires equal ranks: " + rank + " vs " + otherShape.length);
        }
        for (int i = 0; i < rank; i++) {
            if (otherShape[i] != shape[i]) {
                throw new IllegalArgumentException("Elementwise operation requires identical shapes, found "
                        + java.util.Arrays.toString(shape) + " vs " + java.util.Arrays.toString(otherShape));
            }
        }
        if (other.getData().length != data.length) {
            throw new IllegalArgumentException("Operand data length (" + other.getData().length + ") does not match (" + data.length + ")");
        }
    }

    @Override
    public Tensor add(Tensor other) {
        validateElementwiseShape(other);
        float[] resultData = new float[(int) size];
        float[] otherData = other.getData();
        for (int i = 0; i < size; i++) {
            resultData[i] = this.data[i] + otherData[i];
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor sub(Tensor other) {
        validateElementwiseShape(other);
        float[] resultData = new float[(int) size];
        float[] otherData = other.getData();
        for (int i = 0; i < size; i++) {
            resultData[i] = this.data[i] - otherData[i];
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor mul(Tensor other) {
        validateElementwiseShape(other);
        float[] resultData = new float[(int) size];
        float[] otherData = other.getData();
        for (int i = 0; i < size; i++) {
            resultData[i] = this.data[i] * otherData[i];
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor div(Tensor other) {
        validateElementwiseShape(other);
        float[] resultData = new float[(int) size];
        float[] otherData = other.getData();
        for (int i = 0; i < size; i++) {
            if (otherData[i] == 0.0f) {
                throw new ArithmeticException("Division by zero at element " + i + " in tensor division");
            }
            resultData[i] = this.data[i] / otherData[i];
        }
        return SimpleTensor.dataOnly(shape, resultData);
    }

    @Override
    public Tensor matmul(Tensor other) {
        if (this.rank != 2 || other.getRank() != 2) {
            throw new UnsupportedOperationException("Matmul only supported for rank 2 tensors");
        }
        if (this.shape[1] != other.getShape()[0]) {
            throw new IllegalArgumentException("Incompatible shapes for matmul");
        }

        int m = (int) this.shape[0];
        int n = (int) this.shape[1];
        int p = (int) other.getShape()[1];

        float[] resultData = new float[m * p];
        float[] otherData = other.getData();

        if (m == 1 && p >= 256) {
            float[] aData = this.data;
            java.util.stream.IntStream.range(0, p).parallel().forEach(j -> {
                float sum = 0.0f;
                for (int k = 0; k < n; k++) {
                    float a = aData[k];
                    if (a != 0.0f) {
                        sum += a * otherData[k * p + j];
                    }
                }
                resultData[j] = sum;
            });
            return SimpleTensor.dataOnly(new long[]{1, p}, resultData);
        } else if (m >= 4 && (long) m * p >= 4096) {
            java.util.stream.IntStream.range(0, m).parallel().forEach(i -> {
                int rowOffset = i * n;
                int resOffset = i * p;
                for (int k = 0; k < n; k++) {
                    float a = this.data[rowOffset + k];
                    if (a == 0.0f) continue;
                    int kOffset = k * p;
                    for (int j = 0; j < p; j++) {
                        resultData[resOffset + j] += a * otherData[kOffset + j];
                    }
                }
            });
        } else {
            for (int i = 0; i < m; i++) {
                int rowOffset = i * n;
                int resOffset = i * p;
                for (int k = 0; k < n; k++) {
                    float a = this.data[rowOffset + k];
                    if (a == 0.0f) continue;
                    int kOffset = k * p;
                    for (int j = 0; j < p; j++) {
                        resultData[resOffset + j] += a * otherData[kOffset + j];
                    }
                }
            }
        }
        return SimpleTensor.dataOnly(new long[]{m, p}, resultData);
    }

    @Override
    public Tensor transposeMatmul(Tensor other) {
        if (this.rank != 2 || other.getRank() != 2) {
            throw new UnsupportedOperationException("Matmul only supported for rank 2 tensors");
        }
        int inner = (int) this.shape[0];
        int rows = (int) this.shape[1];
        if (inner != other.getShape()[0]) {
            throw new IllegalArgumentException("Incompatible shapes for transposed-left matmul");
        }
        int cols = (int) other.getShape()[1];
        float[] otherData = other.getData();
        float[] result = new float[rows * cols];
        if (rows >= 4 && (long) rows * cols >= 4096) {
            java.util.stream.IntStream.range(0, rows).parallel().forEach(r -> {
                int resOffset = r * cols;
                for (int k = 0; k < inner; k++) {
                    float a = this.data[k * rows + r];
                    if (a == 0.0f) continue;
                    int kOffset = k * cols;
                    for (int j = 0; j < cols; j++) {
                        result[resOffset + j] += a * otherData[kOffset + j];
                    }
                }
            });
        } else {
            for (int r = 0; r < rows; r++) {
                int resOffset = r * cols;
                for (int k = 0; k < inner; k++) {
                    float a = this.data[k * rows + r];
                    if (a == 0.0f) continue;
                    int kOffset = k * cols;
                    for (int j = 0; j < cols; j++) {
                        result[resOffset + j] += a * otherData[kOffset + j];
                    }
                }
            }
        }
        return SimpleTensor.dataOnly(new long[]{rows, cols}, result);
    }

    @Override
    public Tensor matmulTranspose(Tensor other) {
        if (this.rank != 2 || other.getRank() != 2) {
            throw new UnsupportedOperationException("Matmul only supported for rank 2 tensors");
        }
        int rows = (int) this.shape[0];
        int inner = (int) this.shape[1];
        if (inner != other.getShape()[1]) {
            throw new IllegalArgumentException("Incompatible shapes for transposed-right matmul");
        }
        int cols = (int) other.getShape()[0];
        float[] otherData = other.getData();
        float[] result = new float[rows * cols];
        if (rows >= 4 && (long) rows * cols >= 4096) {
            java.util.stream.IntStream.range(0, rows).parallel().forEach(r -> {
                int rowOffset = r * inner;
                int resOffset = r * cols;
                for (int k = 0; k < inner; k++) {
                    float a = this.data[rowOffset + k];
                    if (a == 0.0f) continue;
                    for (int j = 0; j < cols; j++) {
                        result[resOffset + j] += a * otherData[j * inner + k];
                    }
                }
            });
        } else {
            for (int r = 0; r < rows; r++) {
                int rowOffset = r * inner;
                int resOffset = r * cols;
                for (int k = 0; k < inner; k++) {
                    float a = this.data[rowOffset + k];
                    if (a == 0.0f) continue;
                    for (int j = 0; j < cols; j++) {
                        result[resOffset + j] += a * otherData[j * inner + k];
                    }
                }
            }
        }
        return SimpleTensor.dataOnly(new long[]{rows, cols}, result);
    }

    @Override
    public Tensor transpose() {
        if (this.rank != 2) {
            throw new UnsupportedOperationException("Transpose only supported for rank 2 tensors");
        }
        int m = (int) this.shape[0];
        int n = (int) this.shape[1];
        float[] resultData = new float[m * n];
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < n; j++) {
                resultData[j * m + i] = this.data[i * n + j];
            }
        }
        return SimpleTensor.dataOnly(new long[]{n, m}, resultData);
    }

    public static Tensor concatRowWise(Tensor t1, Tensor t2) {
        if (t1 == null) return t2;
        if (t2 == null) return t1;

        long[] shape1 = t1.getShape();
        long[] shape2 = t2.getShape();

        int rows1 = (int) shape1[0];
        int cols1 = (int) shape1[1];
        int rows2 = (int) shape2[0];
        int cols2 = (int) shape2[1];

        if (cols1 != cols2) {
            throw new IllegalArgumentException("Column dimensions must match for row-wise concatenation: " + cols1 + " vs " + cols2);
        }

        int newRows = rows1 + rows2;
        float[] newProps = new float[newRows * cols1];
        System.arraycopy(t1.getData(), 0, newProps, 0, rows1 * cols1);
        System.arraycopy(t2.getData(), 0, newProps, rows1 * cols1, rows2 * cols1);

        return SimpleTensor.dataOnly(new long[]{newRows, cols1}, newProps);
    }

    @Override
    public int getRank() {
        return rank;
    }

    @Override
    public long getSize() {
        return size;
    }
}
