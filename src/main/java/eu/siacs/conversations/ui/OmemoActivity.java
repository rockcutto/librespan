package eu.siacs.conversations.ui;

import android.content.Intent;
import android.view.ContextMenu;
import android.view.MenuItem;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.databinding.DataBindingUtil;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;


import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.OmemoTrustUxStore;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlSession;
import eu.siacs.conversations.databinding.ContactKeyBinding;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.utils.XmppUri;

public abstract class OmemoActivity extends XmppActivity {

	private Account mSelectedAccount;
	private String mSelectedFingerprint;

	protected XmppUri mPendingFingerprintVerificationUri = null;

	@Override
	public void onCreateContextMenu(ContextMenu menu, View v, ContextMenu.ContextMenuInfo menuInfo) {
		super.onCreateContextMenu(menu, v, menuInfo);
		Object account = v.getTag(R.id.TAG_ACCOUNT);
		Object fingerprint = v.getTag(R.id.TAG_FINGERPRINT);
		Object fingerprintStatus = v.getTag(R.id.TAG_FINGERPRINT_STATUS);
		if (account instanceof Account
				&& fingerprint instanceof String
				&& fingerprintStatus instanceof FingerprintStatus) {
			getMenuInflater().inflate(R.menu.omemo_key_context, menu);
			MenuItem distrust = menu.findItem(R.id.distrust_key);
			MenuItem verifyScan = menu.findItem(R.id.verify_scan);
			if (this instanceof TrustKeysActivity) {
				distrust.setVisible(false);
				verifyScan.setVisible(false);
			} else {
				FingerprintStatus status = (FingerprintStatus) fingerprintStatus;
				if (!status.isActive() || status.isVerified()) {
					verifyScan.setVisible(false);
				}
				distrust.setVisible(status.isVerified() || (!status.isActive() && status.isTrusted()));
				if (this instanceof ContactDetailsActivity) {
					verifyScan.setVisible(false);
				}
			}
			this.mSelectedAccount = (Account) account;
			this.mSelectedFingerprint = (String) fingerprint;
		}
	}

	@Override
	public boolean onContextItemSelected(MenuItem item) {
		switch (item.getItemId()) {
			case R.id.distrust_key:
				showPurgeKeyDialog(mSelectedAccount, mSelectedFingerprint);
				break;
			case R.id.copy_omemo_key:
				copyOmemoFingerprint(mSelectedFingerprint);
				break;
			case R.id.verify_scan:
				ScanActivity.scan(this);
				break;
		}
		return true;
	}

	@Override
	public void onActivityResult(final int requestCode, final int resultCode, final Intent intent) {
		super.onActivityResult(requestCode, resultCode, intent);
		if (requestCode == ScanActivity.REQUEST_SCAN_QR_CODE && resultCode == RESULT_OK) {
			String result = intent.getStringExtra(ScanActivity.INTENT_EXTRA_RESULT);
			XmppUri uri = new XmppUri(result == null ? "" : result);
			if (xmppConnectionServiceBound) {
				processFingerprintVerification(uri);
			} else {
				this.mPendingFingerprintVerificationUri = uri;
			}
		}
	}

	protected abstract void processFingerprintVerification(XmppUri uri);

	protected void copyOmemoFingerprint(String fingerprint) {
		if (copyTextToClipboard(CryptoHelper.prettifyFingerprint(fingerprint.substring(2)), R.string.omemo_fingerprint)) {
			Toast.makeText(
					this,
					R.string.toast_message_omemo_fingerprint,
					Toast.LENGTH_SHORT).show();
		}
	}

	protected void addFingerprintRow(LinearLayout keys, final XmppAxolotlSession session, boolean highlight) {
		final Account account = session.getAccount();
		final String fingerprint = session.getFingerprint();
		addFingerprintRowWithListeners(keys,
				session.getAccount(),
				fingerprint,
				highlight,
				session.getTrust(),
				true,
				true,
				(buttonView, isChecked) -> account.getAxolotlService().setFingerprintTrust(fingerprint, FingerprintStatus.createActive(isChecked)));
	}

	protected void addContactFingerprintRow(
			LinearLayout keys,
			final Account account,
			final eu.siacs.conversations.xmpp.Jid contactJid,
			final XmppAxolotlSession session,
			final OmemoTrustUxStore.State uxState,
			final boolean highlight,
			final OmemoTrustUxStore trustUxStore) {
		addContactFingerprintRow(keys, account, contactJid, session.getRemoteAddress().getDeviceId(),
				session.getFingerprint(), session.getTrust(), uxState, highlight, trustUxStore);
	}

	protected void addContactFingerprintRow(
			LinearLayout keys, Account account, eu.siacs.conversations.xmpp.Jid contactJid,
			int deviceId, String fingerprint, FingerprintStatus status,
			OmemoTrustUxStore.State uxState, boolean highlight, OmemoTrustUxStore trustUxStore) {
		if (fingerprint == null) {
			return;
		}
		final ContactKeyBinding binding = DataBindingUtil.inflate(
				getLayoutInflater(), R.layout.contact_key, keys, true);

		registerForContextMenu(binding.getRoot());
		binding.getRoot().setTag(R.id.TAG_ACCOUNT, account);
		binding.getRoot().setTag(R.id.TAG_FINGERPRINT, fingerprint);
		binding.getRoot().setTag(R.id.TAG_FINGERPRINT_STATUS, status);

		final String prettyFingerprint = prettifyOmemoFingerprint(fingerprint);
		binding.key.setText(getString(
				R.string.trust_ux_device_details,
				deviceId,
				prettyFingerprint));
		binding.tglTrust.setVisibility(View.GONE);
		binding.buttonEnableDevice.setVisibility(View.GONE);
		binding.buttonRemove.setVisibility(View.GONE);
		binding.verifyDeviceButton.setVisibility(View.GONE);
		binding.verifiedFingerprint.setVisibility(View.GONE);

		switch (uxState) {
			case VERIFIED:
				binding.keyType.setText(getString(R.string.trust_ux_device_title, deviceId));
				binding.key.setText(prettyFingerprint);
				binding.verifiedFingerprint.setVisibility(View.VISIBLE);
				binding.verifiedFingerprint.setAlpha(1.0f);
				break;
			case CHANGED:
				binding.keyType.setText(R.string.trust_ux_state_changed);
				binding.keyType.setTextColor(MaterialColors.getColor(
					binding.keyType, com.google.android.material.R.attr.colorError));
				binding.verifyDeviceButton.setVisibility(View.VISIBLE);
				break;
			case NEW:
				binding.keyType.setText(R.string.trust_ux_state_new);
				binding.verifyDeviceButton.setVisibility(View.VISIBLE);
				break;
			case INACTIVE:
				binding.keyType.setText(R.string.trust_ux_state_inactive);
				binding.key.setTextColor(MaterialColors.getColor(binding.key, com.google.android.material.R.attr.colorOnSurfaceVariant));
				binding.keyType.setTextColor(MaterialColors.getColor(binding.keyType, com.google.android.material.R.attr.colorOnSurfaceVariant));
				break;
			case NEEDS_VERIFICATION:
			default:
				binding.keyType.setText(R.string.trust_ux_state_needs_verification);
				binding.verifyDeviceButton.setVisibility(View.VISIBLE);
				break;
		}

		if (highlight) {
			binding.keyType.setTextColor(MaterialColors.getColor(
				binding.keyType, com.google.android.material.R.attr.colorPrimary));
		}

		if (binding.verifyDeviceButton.getVisibility() == View.VISIBLE) {
			final var crypto = account.getAxolotlService();
			final View.OnClickListener verify = v -> {
				if (crypto != null && crypto == account.getAxolotlService()
						&& canVerifyContactRow(account, contactJid)) {
					showContactVerificationDialog(account, contactJid, deviceId, fingerprint, trustUxStore);
				}
			};
			binding.verifyDeviceButton.setOnClickListener(verify);
			binding.getRoot().setOnClickListener(verify);
			binding.key.setOnClickListener(verify);
			binding.keyType.setOnClickListener(verify);
		} else if (uxState == OmemoTrustUxStore.State.VERIFIED) {
			final View.OnClickListener verifiedToast =
					v -> replaceToast(getString(R.string.this_device_has_been_verified), false);
			binding.getRoot().setOnClickListener(verifiedToast);
			binding.key.setOnClickListener(verifiedToast);
			binding.keyType.setOnClickListener(verifiedToast);
		}
	}

	protected boolean canVerifyContactRow(Account account, eu.siacs.conversations.xmpp.Jid contactJid) {
		return true;
	}

	private void showContactVerificationDialog(
			final Account account,
			final eu.siacs.conversations.xmpp.Jid contactJid,
			final int deviceId,
			final String fingerprint,
			final OmemoTrustUxStore trustUxStore) {
		final var crypto = account.getAxolotlService();
		final String prettyFingerprint = prettifyOmemoFingerprint(fingerprint);
		final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
				.setTitle(R.string.trust_ux_verify_device_title)
				.setMessage(getString(
						R.string.trust_ux_verify_device_message, deviceId, prettyFingerprint))
				.setNegativeButton(R.string.cancel, null)
				.setPositiveButton(
						R.string.trust_ux_confirm,
						(dialog, which) -> {
							final boolean verified = crypto != null
									&& canVerifyContactRow(account, contactJid)
									&& crypto.verifyContactFingerprint(contactJid, deviceId, fingerprint);
							if (verified && trustUxStore != null) {
								trustUxStore.markVerified(
										account, contactJid, deviceId, fingerprint);
							}
							Toast.makeText(this, verified
									? R.string.verified_fingerprints
									: R.string.could_not_verify_fingerprint, Toast.LENGTH_SHORT).show();
							refreshUi();
						});
		if (isCameraFeatureAvailable()) {
			builder.setNeutralButton(
					R.string.trust_ux_scan_qr,
					(dialog, which) -> {
						if (crypto == account.getAxolotlService() && canVerifyContactRow(account, contactJid)) {
							scanContactFingerprint(account, contactJid, deviceId, fingerprint);
						}
					});
		}
		builder.show();
	}

	protected void scanContactFingerprint(final Account account,
			final eu.siacs.conversations.xmpp.Jid contactJid,
			final int deviceId, final String fingerprint) {
		ScanActivity.scan(this);
	}

	private static String prettifyOmemoFingerprint(final String fingerprint) {
		if (fingerprint == null) {
			return "";
		}
		final String printable = fingerprint.startsWith("05") && fingerprint.length() > 2
				? fingerprint.substring(2)
				: fingerprint;
		return CryptoHelper.prettifyFingerprint(printable);
	}

	protected void addFingerprintRowWithListeners(LinearLayout keys, final Account account,
	                                              final String fingerprint,
	                                              boolean highlight,
	                                              FingerprintStatus status,
	                                              boolean showTag,
	                                              boolean undecidedNeedEnablement,
	                                              CompoundButton.OnCheckedChangeListener
			                                              onCheckedChangeListener) {
		ContactKeyBinding binding = DataBindingUtil.inflate(getLayoutInflater(), R.layout.contact_key, keys, true);
		binding.tglTrust.setVisibility(View.VISIBLE);
		registerForContextMenu(binding.getRoot());
		binding.getRoot().setTag(R.id.TAG_ACCOUNT, account);
		binding.getRoot().setTag(R.id.TAG_FINGERPRINT, fingerprint);
		binding.getRoot().setTag(R.id.TAG_FINGERPRINT_STATUS, status);
		boolean x509 = Config.X509_VERIFICATION && status.getTrust() == FingerprintStatus.Trust.VERIFIED_X509;
		final View.OnClickListener toast;
		binding.tglTrust.setChecked(status.isTrusted());

		if (status.isActive()) {
			binding.key.setTextColor(MaterialColors.getColor(binding.key, com.google.android.material.R.attr.colorOnSurface));
			binding.keyType.setTextColor(MaterialColors.getColor(binding.keyType, com.google.android.material.R.attr.colorOnSurface));
			if (status.isVerified()) {
				binding.verifiedFingerprint.setVisibility(View.VISIBLE);
				binding.verifiedFingerprint.setAlpha(1.0f);
				binding.tglTrust.setVisibility(View.GONE);
				binding.verifiedFingerprint.setOnClickListener(v -> replaceToast(getString(R.string.this_device_has_been_verified), false));
				toast = null;
			} else {
				binding.verifiedFingerprint.setVisibility(View.GONE);
				binding.tglTrust.setVisibility(View.VISIBLE);
				binding.tglTrust.setOnCheckedChangeListener(onCheckedChangeListener);
				if (status.getTrust() == FingerprintStatus.Trust.UNDECIDED && undecidedNeedEnablement) {
					binding.buttonEnableDevice.setVisibility(View.VISIBLE);
					binding.buttonEnableDevice.setOnClickListener(v -> {
						account.getAxolotlService().setFingerprintTrust(fingerprint, FingerprintStatus.createActive(false));
						binding.buttonEnableDevice.setVisibility(View.GONE);
						binding.tglTrust.setVisibility(View.VISIBLE);
					});
					binding.tglTrust.setVisibility(View.GONE);
				} else {
					binding.tglTrust.setOnClickListener(null);
					binding.tglTrust.setEnabled(true);
				}
				toast = v -> hideToast();
			}
		} else {
			binding.key.setTextColor(MaterialColors.getColor(binding.key, com.google.android.material.R.attr.colorOnSurfaceVariant));
			binding.keyType.setTextColor(MaterialColors.getColor(binding.keyType, com.google.android.material.R.attr.colorOnSurfaceVariant));
			toast = v -> replaceToast(getString(R.string.this_device_is_no_longer_in_use), false);
			if (status.isVerified()) {
				binding.tglTrust.setVisibility(View.GONE);
				binding.verifiedFingerprint.setVisibility(View.VISIBLE);
				binding.verifiedFingerprint.setAlpha(0.4368f);
				binding.verifiedFingerprint.setOnClickListener(toast);
			} else {
				binding.tglTrust.setVisibility(View.VISIBLE);
				binding.verifiedFingerprint.setVisibility(View.GONE);
				binding.tglTrust.setEnabled(false);
			}
		}

		binding.getRoot().setOnClickListener(toast);
		binding.key.setOnClickListener(toast);
		binding.keyType.setOnClickListener(toast);
		if (showTag) {
			binding.keyType.setText(getString(x509 ? R.string.omemo_fingerprint_x509 : R.string.omemo_fingerprint));
		} else {
			binding.keyType.setVisibility(View.GONE);
		}
		if (highlight) {
			binding.keyType.setTextColor(MaterialColors.getColor(binding.keyType, com.google.android.material.R.attr.colorPrimaryVariant));
			binding.keyType.setText(getString(x509 ? R.string.omemo_fingerprint_x509_selected_message : R.string.omemo_fingerprint_selected_message));
		} else {
			binding.keyType.setText(getString(x509 ? R.string.omemo_fingerprint_x509 : R.string.omemo_fingerprint));
		}

		binding.key.setText(CryptoHelper.prettifyFingerprint(fingerprint.substring(2)));
	}

	public void showPurgeKeyDialog(final Account account, final String fingerprint) {
		final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this);
		builder.setTitle(R.string.distrust_omemo_key);
		builder.setMessage(R.string.distrust_omemo_key_text);
		builder.setNegativeButton(getString(R.string.cancel), null);
		builder.setPositiveButton(R.string.confirm,
				(dialog, which) -> {
					account.getAxolotlService().distrustFingerprint(fingerprint);
					refreshUi();
				});
		builder.create().show();
	}

	@Override
	public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
		ScanActivity.onRequestPermissionResult(this, requestCode, grantResults);
	}
}
