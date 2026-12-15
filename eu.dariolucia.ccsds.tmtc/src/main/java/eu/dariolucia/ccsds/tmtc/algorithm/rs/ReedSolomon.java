/*
 * Reed-Solomon error-correcting code encoder/decoder.
 *
 * Copyright (c) 2017 Project Nayuki
 * https://www.nayuki.io/page/reed-solomon-error-correcting-code-decoder
 *
 */

package eu.dariolucia.ccsds.tmtc.algorithm.rs;

import java.util.Arrays;
import java.util.Objects;

/**
 * Performs Reed-Solomon encoding, error detection and bounded-distance error correction.
 * <p>This class is immutable and thread-safe, but the argument arrays passed into methods are not thread-safe.</p>
 */
public final class ReedSolomon {

	/*---- Fields ----*/
	
	/** The number of values in each message. Always at least 1. */
	public final int messageLen;
	
	/** The number of error correction values to expand the message by. Always at least 1. */
	public final int eccLen;
	
	/** The number of values in each codeword, equal to messageLen + eccLen. Always at least 2. */
	public final int codewordLen;

	// The field for message and codeword values, and for performing arithmetic operations on values. Not null.
	private final BinaryField f;
	
	// An element of the field whose powers generate all the non-zero elements of the field. Not null.
	private final int generator;

	// Initial root
	private final int initialRoot;

	// Generator polynomial
	private final int[] genPoly;

	/*---- Constructor ----*/
	
	/**
	 * Constructs a Reed-Solomon encoder-decoder with the specified field, lengths, and other parameters.
	 * @param fieldMod the field modulus
	 * @param gen a primitive element of the field
	 * @param msgLen the length of message arrays, which must be positive
	 * @param eccLen the number of parity symbols, which must be positive
	 * @param initialRoot the exponent of the first generator root
	 * @throws IllegalArgumentException if either length is nonpositive or their sum exceeds {@link Integer#MAX_VALUE}
	 */
	public ReedSolomon(int fieldMod, int gen, int msgLen, int eccLen, int initialRoot) {
		// Check arguments
		if (msgLen <= 0 || eccLen <= 0 || Integer.MAX_VALUE - msgLen < eccLen)
			throw new IllegalArgumentException("Invalid message or ECC length");
		
		// Assign fields
		this.f = new BinaryField(fieldMod);
		this.generator = gen;
		this.messageLen = msgLen;
		this.eccLen = eccLen;
		this.codewordLen = msgLen + eccLen;
		this.initialRoot = initialRoot;
		// Make the generator polynomial (this doesn't depend on the message)
		this.genPoly = makeGeneratorPolynomial();
	}

	/*---- Encoder methods ----*/
	
	/**
	 * Returns a new array representing the codeword produced by encoding the specified message.
	 * If the message has the correct length and all its values are
	 * valid in the field, then this method is guaranteed to succeed.
	 * @param message the message to encode, whose length must equal {@code this.messageLen}
	 * @return a new array representing the codeword values
	 * @throws NullPointerException if the message array or any of its elements are {@code null}
	 * @throws IllegalArgumentException if the message array has the wrong length
	 */
	public byte[] encode(byte[] message) {
		// Check arguments
		Objects.requireNonNull(message);
		if (message.length != messageLen)
			throw new IllegalArgumentException("Invalid message length");

		// Compute the remainder ((message(x) * x^eccLen) mod genPoly(x)) by performing polynomial division.
		// Process message bytes (polynomial coefficients) from the highest monomial power to the lowest power
		byte[] eccPoly = new byte[eccLen];
		Arrays.fill(eccPoly, (byte) BinaryField.ZERO);
		for (int i = messageLen - 1; i >= 0; i--) {
			int factor = f.fadd(Byte.toUnsignedInt(message[i]), Byte.toUnsignedInt(eccPoly[eccLen - 1]));
			System.arraycopy(eccPoly, 0, eccPoly, 1, eccLen - 1);
			eccPoly[0] = (byte) BinaryField.ZERO;
			for (int j = 0; j < eccLen; j++)
				eccPoly[j] = (byte) f.fadd(Byte.toUnsignedInt(eccPoly[j]), f.fmultiply(genPoly[j], factor)); // outer fsubtract replaced with fadd
		}
		
		// Negate the remainder
		for (int i = 0; i < eccPoly.length; i++) {
			eccPoly[i] = (byte) f.negate(Byte.toUnsignedInt(eccPoly[i]));
		}
		
		// Concatenate the message and ECC polynomials
		byte[] result = new byte[codewordLen];
		System.arraycopy(eccPoly, 0, result, 0, eccLen);
		System.arraycopy(message, 0, result, eccLen, messageLen);
		return result;
	}
	
	// Computes the generator polynomial by multiplying powers of the generator value:
	// genPoly(x) = (x - gen^0) * (x - gen^1) * ... * (x - gen^(eccLen-1)).
	// The resulting array of coefficients is in little endian, i.e. from lowest to highest power, except
	// that the very highest power (the coefficient for the x^eccLen term) is omitted because it's always 1.
	// The result of this method can be pre-computed because it doesn't depend on the message to be encoded.

	// Modified to introduce the support of initialRoot
	private int[] makeGeneratorPolynomial() {
		// Start with the polynomial of 1*x^0, which is the multiplicative identity
		int[] result = new int[eccLen];
		Arrays.fill(result, BinaryField.ZERO);
		result[0] = BinaryField.ONE;

		int genPow = pow(generator, initialRoot); // Original: (2, initialRoot)
		for (int i = 0; i < eccLen; i++) {
			// At this point, genPow == generator^i.
			// Multiply the current genPoly by (x - generator^i)
			for (int j = eccLen - 1; j >= 0; j--) {
				result[j] = f.multiply(f.negate(genPow), result[j]);
				if (j >= 1)
					result[j] = f.add(result[j - 1], result[j]);
			}
			genPow = f.multiply(generator, genPow);
		}
		return result;
	}

	/*---- Decoder methods ----*/

	/**
	 * Remove the RS symbols from the specified codeword, returning either the correct message or {@code null}.
	 * @param codeword the codeword to check, whose length must equal {@code this.codewordLen}
	 * @param checkForErrors whether to reject codewords with nonzero syndromes
	 * @return a new array representing the decoded message, or {@code null} to indicate failure
	 * @throws NullPointerException if the codeword is {@code null}
	 * @throws IllegalArgumentException if the codeword array has the wrong length
	 */
	public byte[] check(byte[] codeword, boolean checkForErrors) {
		// Check arguments
		Objects.requireNonNull(codeword);
		if (codeword.length != codewordLen)
			throw new IllegalArgumentException("Invalid codeword length");

		// Calculate and check syndromes
		if(checkForErrors) {
			int[] syndromes = calculateSyndromes(codeword);
			if (!areAllZero(syndromes)) {
				return null;
			}
		}
		// Extract the message part of the codeword
		return Arrays.copyOfRange(codeword, eccLen, codeword.length);
	}

	/**
	 * Corrects up to {@code eccLen / 2} erroneous symbols and extracts the message.
	 * The input is left untouched. With more errors, decoding can fail or yield another valid codeword.
	 *
	 * @param codeword the codeword in coefficient order, with parity first
	 * @return a new message array, or {@code null} if correction fails
	 * @throws IllegalArgumentException if the codeword has the wrong length
	 */
	public byte[] correct(byte[] codeword) {
		int[] syndromes = calculateSyndromes(codeword);
		if (areAllZero(syndromes)) {
			return check(codeword, false);
		}

		int[] locator = findErrorLocator(syndromes);
		int degree = locator.length - 1;
		if (degree == 0 || degree > eccLen / 2) {
			return null;
		}

		// The error evaluator is (syndrome polynomial * locator) modulo x^degree.
		int[] evaluator = new int[degree];
		for (int i = 0; i < degree; i++) {
			for (int j = 0; j <= i; j++) {
				evaluator[i] ^= f.fmultiply(locator[j], syndromes[i - j]);
			}
		}

		byte[] corrected = codeword.clone();
		int roots = 0;
		int location = BinaryField.ONE;
		int inverseLocation = BinaryField.ONE;
		int inverseGenerator = inverse(generator);
		// Chien search: coefficient i is erroneous when the locator vanishes at generator^(-i).
		for (int i = 0; i < codewordLen; i++) {
			if (evaluatePolynomial(locator, inverseLocation) == 0) {
				int derivative = 0;
				// In characteristic two, only odd powers contribute to the derivative.
				int squared = f.fmultiply(inverseLocation, inverseLocation);
				for (int j = degree % 2 == 0 ? degree - 1 : degree; j >= 1; j -= 2) {
					derivative = f.fmultiply(derivative, squared) ^ locator[j];
				}
				if (derivative == 0) {
					return null;
				}
				// Forney's formula includes X^(1-initialRoot) for roots starting at generator^initialRoot.
				int scale = initialRoot == 0 ? location : pow(inverseLocation, initialRoot - 1);
				int magnitude = f.fmultiply(evaluatePolynomial(evaluator, inverseLocation), inverse(derivative));
				corrected[i] ^= (byte) f.fmultiply(magnitude, scale);
				roots++;
			}
			location = f.fmultiply(location, generator);
			inverseLocation = f.fmultiply(inverseLocation, inverseGenerator);
		}

		// Reject missing or out-of-range roots and verify every syndrome after correction.
		return roots == degree ? check(corrected, true) : null;
	}

	// Berlekamp-Massey finds the shortest recurrence for the syndrome sequence.
	// The locator and previous locator have constant coefficient 1.
	private int[] findErrorLocator(int[] syndromes) {
		int[] locator = new int[eccLen + 1];
		int[] previous = new int[eccLen + 1];
		locator[0] = previous[0] = BinaryField.ONE;
		int degree = 0;
		int shift = 1;
		int previousDiscrepancy = BinaryField.ONE;

		for (int i = 0; i < eccLen; i++, shift++) {
			int discrepancy = syndromes[i];
			for (int j = 1; j <= degree; j++) {
				discrepancy ^= f.fmultiply(locator[j], syndromes[i - j]);
			}
			if (discrepancy == 0) {
				continue;
			}

			boolean increasesDegree = 2 * degree <= i;
			int[] savedLocator = increasesDegree ? locator.clone() : locator;
			int scale = f.fmultiply(discrepancy, inverse(previousDiscrepancy));
			for (int j = 0; j + shift < locator.length; j++) {
				locator[j + shift] ^= f.fmultiply(scale, previous[j]);
			}
			if (increasesDegree) {
				degree = i + 1 - degree;
				previous = savedLocator;
				previousDiscrepancy = discrepancy;
				shift = 0;
			}
		}
		return Arrays.copyOf(locator, degree + 1);
	}

	private int evaluatePolynomial(int[] coefficients, int point) {
		int result = 0;
		for (int i = coefficients.length - 1; i >= 0; i--) {
			result = f.fmultiply(result, point) ^ coefficients[i];
		}
		return result;
	}

	// For nonzero x, x^(field size - 1) = 1.
	private int inverse(int value) {
		return pow(value, f.size - 2);
	}

	// Returns a new array representing the sequence of syndrome values for the given codeword.
	// To summarize the math, syndrome[i] = codeword(generator^(initialRoot + i)).

	// Modified to introduce the support of initialRoot
	private int[] calculateSyndromes(byte[] codeword) {
		// Check arguments
		Objects.requireNonNull(codeword);
		if (codeword.length != codewordLen)
			throw new IllegalArgumentException();

		// Evaluate the codeword polynomial at generator powers
		int[] result = new int[eccLen];
		int genPow = pow(generator, initialRoot); // Original: f.one()
		for (int i = 0; i < result.length; i++) {
			result[i] = evaluatePolynomial(codeword, genPow);
			genPow = f.multiply(generator, genPow);
		}
		return result;
	}

	/*---- Simple utility methods ----*/

	// Returns the value of the given polynomial at the given point. The polynomial is represented
	// in little endian. In other words, this method evaluates result = polynomial(point)
	// = polynomial[0]*point^0 + polynomial[1]*point^1 + ... + ponylomial[len-1]*point^(len-1).
	private int evaluatePolynomial(byte[] polynomial, int point) {
		// Horner's method
		int result = BinaryField.ZERO;
		for (int i = polynomial.length - 1; i >= 0; i--) {
			result = f.fmultiply(point, result);
			result = f.fadd(Byte.toUnsignedInt(polynomial[i]), result);
		}
		return result;
	}

	// Tests whether all elements of the given array are equal to the field's zero element.
	private boolean areAllZero(int[] array) {
		for (int val : array) {
			if (!f.equals(val, BinaryField.ZERO)) {
				return false;
			}
		}
		return true;
	}

	// Returns the given field element raised to the given power. The power must be non-negative.
	private int pow(int base, int exp) {
		if (exp < 0) {
			throw new IllegalArgumentException("Power " + exp + " is negative");
		}
		int result = BinaryField.ONE;
		for (int i = 0; i < exp; i++) {
			result = f.multiply(base, result);
		}
		return result;
	}

	/**
	 * A Galois field of the form GF(2^n/mod). Each element of this kind of field is a
	 * polynomial of degree less than n where each monomial coefficient is either 0 or 1.
	 * Both the field and the elements are immutable and thread-safe.
	 */
	public static final class BinaryField {

		public static final int ZERO = 0;
		public static final int ONE = 1;

		/*---- Fields ----*/

		/**
		 * The modulus of this field represented as a string of bits in natural order.
		 * For example, the modulus x^5 + x^1 + x^0 is represented by the integer value 0b100011 (binary) or 35 (decimal).
		 */
		final int modulus;


		/**
		 * The number of (unique) elements in this field. It is a positive power of 2, e.g. 2, 4, 8, 16, etc.
		 * The size of the field is equal to 2 to the power of the degree of the modulus.
		 */
		final int size;

		final int[][] precomputedAddTable;

		final int[][] precomputedMulTable;

		/*---- Constructor ----*/

		/**
		 * Constructs a binary field with the specified modulus. The modulus must have degree
		 * between 1 and 30, inclusive. Also the modulus must be irreducible (not factorable)
		 * in Z_2, but this critical property is not checked by the constructor.
		 *
		 * @param mod the modulus
		 */
		BinaryField(int mod) {
			if (mod == 0) {
				throw new IllegalArgumentException("Division by zero");
			}
			if (mod == 1) {
				throw new IllegalArgumentException("Degenerate field");
			}
			if (mod < 0) {
				throw new IllegalArgumentException("Modulus too large");
			}
			int degree = 31 - Integer.numberOfLeadingZeros(mod);
			modulus = mod;
			size = 1 << degree;

			// Compute operation tables
			precomputedAddTable = new int[size][size];
			precomputedMulTable = new int[size][size];
			for(int i = 0; i < size; ++i) {
				for(int j = 0; j < size; ++j) {
					precomputedAddTable[i][j] = add(i,j);
					precomputedMulTable[i][j] = multiply(i,j);
				}
			}
		}

		/*---- Methods ----*/

		// Checks if the given object is non-null and within the range
		// of valid values, and returns the unboxed primitive value.
		private int check(int x) {
			int y = x;
			if (y < 0 || y >= size) {
				throw new IllegalArgumentException("Not an element of this field: " + y);
			}
			return y;
		}

		public boolean equals(int x, int y) {
			return check(x) == check(y);
		}

		public int negate(int x) {
			return check(x);
		}

		public int fadd(int x, int y) {
			return precomputedAddTable[x][y];
		}

		public int add(int x, int y) {
			return check(x) ^ check(y);
		}

		public int fsubtract(int x, int y) {
			return fadd(x, y);
		}

		public int subtract(int x, int y) {
			return add(x, y);
		}

		public int fmultiply(int x, int y) {
			return precomputedMulTable[x][y];
		}

		public int multiply(int x, int y) {
			return multiplyImpl(check(x), check(y));
		}

		private int multiplyImpl(int x, int y) {
			int result = 0;
			for (; y != 0; y >>>= 1) {
				if ((y & 1) != 0) {
					result ^= x;
				}
				x <<= 1;
				if (x >= size) {
					x ^= modulus;
				}
			}
			return result;
		}
	}
}
