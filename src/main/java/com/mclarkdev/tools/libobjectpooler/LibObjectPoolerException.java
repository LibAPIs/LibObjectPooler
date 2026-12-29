package com.mclarkdev.tools.libobjectpooler;

/**
 * LibObjectPooler // LibObjectPoolerException
 * 
 * @author Matthew R. Clark (MClarkDev.com, 2021-2026)
 */
public class LibObjectPoolerException extends RuntimeException {

	private static final long serialVersionUID = 1;

	/**
	 * Instantiate a new pooler exception.
	 * 
	 * @param message the exception message
	 */
	public LibObjectPoolerException(String message) {
		super(message);
	}

	/**
	 * Preserves the underlying failure with a pool-specific explanation.
	 *
	 * @param message detail message
	 * @param cause original failure
	 */
	public LibObjectPoolerException(String message, Throwable cause) {
		super(message, cause);
	}
}
