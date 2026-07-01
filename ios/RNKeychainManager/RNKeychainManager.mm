//
//  RNKeychainManager.m
//  RNKeychainManager
//
//  Created by Joel Arvidsson on 2015-05-20.
//  Copyright (c) 2015 Joel Arvidsson. All rights reserved.
//

#import <Security/Security.h>
#import <LocalAuthentication/LocalAuthentication.h>
#import "RNKeychainManager.h"
#import <React/RCTConvert.h>

#if __has_include("RCTUtils.h")
#import "RCTUtils.h"
#else
#import <React/RCTUtils.h>
#endif

#if TARGET_OS_IOS || TARGET_OS_VISION
#import <LocalAuthentication/LAContext.h>
#endif

@implementation RNKeychainManager

RCT_EXPORT_MODULE();

+ (BOOL)requiresMainQueueSetup
{
  return NO;
}

- (dispatch_queue_t)methodQueue
{
  return dispatch_queue_create("com.oblador.KeychainQueue", DISPATCH_QUEUE_SERIAL);
}

// Authentication errors
static NSString * const RNKeychainErrorPasscodeNotSet = @"E_PASSCODE_NOT_SET";
static NSString * const RNKeychainErrorBiometricNotEnrolled = @"E_BIOMETRIC_NOT_ENROLLED";
static NSString * const RNKeychainErrorBiometricUnavailable = @"E_BIOMETRIC_UNAVAILABLE";
static NSString * const RNKeychainErrorBiometricLockout = @"E_BIOMETRIC_LOCKOUT";
static NSString * const RNKeychainErrorAuthInteractionNotAllowed = @"E_AUTH_INTERACTION_NOT_ALLOWED";
static NSString * const RNKeychainErrorAuthCanceled = @"E_AUTH_CANCELED";
static NSString * const RNKeychainErrorAuthError = @"E_AUTH_ERROR";

// Misc errors
static NSString * const RNKeychainErrorInvalidParameters = @"E_INVALID_PARAMETERS";
static NSString * const RNKeychainErrorStorageAccessError = @"E_STORAGE_ACCESS_ERROR";
static NSString * const RNKeychainErrorInternalError = @"E_INTERNAL_ERROR";

#if TARGET_OS_IOS || TARGET_OS_VISION
// Maps LocalAuthentication errors to our standardized error codes
NSString *laErrorCode(NSError *error)
{
  switch (error.code) {
    case LAErrorPasscodeNotSet:
      return RNKeychainErrorPasscodeNotSet;

    case LAErrorBiometryNotAvailable:
      return RNKeychainErrorBiometricUnavailable;

    case LAErrorBiometryNotEnrolled:
      return RNKeychainErrorBiometricNotEnrolled;

    case LAErrorUserCancel:
    case LAErrorSystemCancel:
    case LAErrorAppCancel:
      return RNKeychainErrorAuthCanceled;

    case LAErrorBiometryLockout:
      return RNKeychainErrorBiometricLockout;

    case LAErrorNotInteractive:
      return RNKeychainErrorAuthInteractionNotAllowed;

    case LAErrorAuthenticationFailed:
      return RNKeychainErrorAuthError;

    default:
      return RNKeychainErrorInternalError;
  }
}
#endif

// Maps Security Framework errors to our standardized error codes
NSDictionary *secErrorInfo(NSError *error)
{
  switch (error.code) {
    case errSecUnimplemented:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"Function or operation not implemented."
      };
    case errSecIO:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"I/O error."
      };
    case errSecOpWr:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"File already open with write permission."
      };
    case errSecAllocate:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"Failed to allocate memory."
      };
    case errSecNotAvailable:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"No keychain is available. You may need to restart your computer."
      };
    case errSecDecode:
      return @{
        @"code": RNKeychainErrorStorageAccessError,
        @"message": @"Unable to decode the provided data."
      };

    case errSecParam:
      return @{
        @"code": RNKeychainErrorInvalidParameters,
        @"message": @"One or more parameters passed to a function where not valid."
      };
    case errSecBadReq:
      return @{
        @"code": RNKeychainErrorInvalidParameters,
        @"message": @"Bad parameter or invalid state for operation."
      };
    case errSecMissingEntitlement:
      return @{
        @"code": RNKeychainErrorInvalidParameters,
        @"message": @"Internal error when a required entitlement isn't present."
      };

    case errSecUserCanceled:
      return @{
        @"code": RNKeychainErrorAuthCanceled,
        @"message": @"User canceled the operation."
      };

    case errSecAuthFailed:
      return @{
        @"code": RNKeychainErrorAuthError,
        @"message": @"The user name or passphrase you entered is not correct."
      };

    case errSecInteractionNotAllowed:
      return @{
        @"code": RNKeychainErrorAuthInteractionNotAllowed,
        @"message": @"User interaction is not allowed."
      };

    default:
      return @{
        @"code": RNKeychainErrorInternalError,
        @"message": error.localizedDescription
      };
  }
}

NSDictionary *errorInfo(NSError *error)
{
  #if TARGET_OS_IOS || TARGET_OS_VISION
    if ([error.domain isEqualToString:LAErrorDomain]) {
      NSString *code = laErrorCode(error);

      return @{
        @"code": code,
        @"message": error.localizedDescription
      };
    }
  #endif

  if ([error.domain isEqualToString:NSOSStatusErrorDomain]) {
    return secErrorInfo(error);
  }

  return @{
    @"code": RNKeychainErrorInternalError,
    @"message": error.localizedDescription
  };
}

void rejectWithError(RCTPromiseRejectBlock reject, NSError *error)
{
  NSDictionary *info = errorInfo(error);
  return reject(info[@"code"], info[@"message"], nil);
}

CFStringRef accessibleValue(NSDictionary *options)
{
  if (options && options[@"accessible"] != nil) {
    NSDictionary *keyMap = @{
      @"AccessibleWhenUnlocked": (__bridge NSString *)kSecAttrAccessibleWhenUnlocked,
      @"AccessibleAfterFirstUnlock": (__bridge NSString *)kSecAttrAccessibleAfterFirstUnlock,
      @"AccessibleAlways": (__bridge NSString *)kSecAttrAccessibleAlways,
      @"AccessibleWhenPasscodeSetThisDeviceOnly": (__bridge NSString *)kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly,
      @"AccessibleWhenUnlockedThisDeviceOnly": (__bridge NSString *)kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
      @"AccessibleAfterFirstUnlockThisDeviceOnly": (__bridge NSString *)kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
    };
    NSString *result = keyMap[options[@"accessible"]];
    if (result) {
      return (__bridge CFStringRef)result;
    }
  }
  return kSecAttrAccessibleAfterFirstUnlock;
}

NSString *serviceValue(NSDictionary *options)
{
  if (options && options[@"service"] != nil) {
    return options[@"service"];
  }
  return [[NSBundle mainBundle] bundleIdentifier];
}

NSString *serverValue(NSDictionary *options)
{
  if (options && options[@"server"] != nil) {
    return options[@"server"];
  }
  return @"";
}

NSString *accessGroupValue(NSDictionary *options)
{
  if (options && options[@"accessGroup"] != nil) {
    return options[@"accessGroup"];
  }
  return nil;
}

CFBooleanRef cloudSyncValue(NSDictionary *options)
{
  id cloudSync = options[@"cloudSync"];
  if ([cloudSync isKindOfClass:[NSNumber class]] && [cloudSync boolValue]) {
    return kCFBooleanTrue;
  }
  return kCFBooleanFalse;
}

NSString *authenticationPromptValue(NSDictionary *options)
{
  if (options && options[@"authenticationPrompt"] != nil && options[@"authenticationPrompt"][@"title"]) {
    return options[@"authenticationPrompt"][@"title"];
  }
  return nil;
}

#pragma mark - Proposed functionality - Helpers

#define kAuthenticationType @"authenticationType"
#define kAuthenticationTypeBiometrics @"AuthenticationWithBiometrics"

#define kAuthenticationFreshness @"authenticationFreshness"
#define kAuthenticationFreshnessRequireFresh @"RequireFresh"

#define kAccessControlType @"accessControl"
#define kAccessControlUserPresence @"UserPresence"
#define kAccessControlBiometryAny @"BiometryAny"
#define kAccessControlBiometryCurrentSet @"BiometryCurrentSet"
#define kAccessControlDevicePasscode @"DevicePasscode"
#define kAccessControlApplicationPassword @"ApplicationPassword"
#define kAccessControlBiometryAnyOrDevicePasscode @"BiometryAnyOrDevicePasscode"
#define kAccessControlBiometryCurrentSetOrDevicePasscode @"BiometryCurrentSetOrDevicePasscode"

#define kBiometryTypeTouchID @"TouchID"
#define kBiometryTypeFaceID @"FaceID"
#define kBiometryTypeOpticID @"OpticID"

#if TARGET_OS_IOS || TARGET_OS_VISION
LAPolicy authPolicy(NSDictionary *options)
{
  if (options && options[kAuthenticationType]) {
    if ([ options[kAuthenticationType] isEqualToString:kAuthenticationTypeBiometrics ]) {
      return LAPolicyDeviceOwnerAuthenticationWithBiometrics;
    }
  }
  return LAPolicyDeviceOwnerAuthentication;
}
#endif

SecAccessControlCreateFlags accessControlValue(NSDictionary *options)
{
  if (options && options[kAccessControlType] && [options[kAccessControlType] isKindOfClass:[NSString class]]) {
    if ([options[kAccessControlType] isEqualToString: kAccessControlUserPresence]) {
      return kSecAccessControlUserPresence;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlBiometryAny]) {
      return kSecAccessControlTouchIDAny;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlBiometryCurrentSet]) {
      return kSecAccessControlTouchIDCurrentSet;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlDevicePasscode]) {
      return kSecAccessControlDevicePasscode;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlBiometryAnyOrDevicePasscode]) {
      return kSecAccessControlTouchIDAny|kSecAccessControlOr|kSecAccessControlDevicePasscode;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlBiometryCurrentSetOrDevicePasscode]) {
      return kSecAccessControlTouchIDCurrentSet|kSecAccessControlOr|kSecAccessControlDevicePasscode;
    }
    else if ([options[kAccessControlType] isEqualToString: kAccessControlApplicationPassword]) {
      return kSecAccessControlApplicationPassword;
    }
  }
  return 0;
}

// Keychain fills in these primary-key defaults when an internet password is added.
static NSDictionary *internetPasswordIdentity(NSString *server)
{
  return @{
    (__bridge id)kSecClass: (__bridge id)kSecClassInternetPassword,
    (__bridge id)kSecAttrServer: server,
    (__bridge id)kSecAttrSecurityDomain: @"",
    (__bridge id)kSecAttrProtocol: @0,
    (__bridge id)kSecAttrAuthenticationType: @"",
    (__bridge id)kSecAttrPort: @0,
    (__bridge id)kSecAttrPath: @"",
  };
}

static NSString *cachedDefaultAccessGroup;

// An add without an access group uses the first group in the app's entitlements.
// An update without one searches every group. Ask Keychain for the group it actually
// assigns, once per process. Only cache a successful lookup (the device may be locked).
static OSStatus defaultAccessGroup(NSString **group) API_AVAILABLE(macos(10.15))
{
  @synchronized (RNKeychainManager.class) {
    if (!cachedDefaultAccessGroup) {
      NSDictionary *probe = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: @"com.oblador.react-native-keychain.access-group",
        (__bridge id)kSecAttrAccount: NSUUID.UUID.UUIDString,
        (__bridge id)kSecAttrAccessible: (__bridge id)kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        (__bridge id)kSecUseDataProtectionKeychain: @YES,
        (__bridge id)kSecReturnAttributes: @YES,
        (__bridge id)kSecReturnPersistentRef: @YES,
      };
      CFTypeRef result = NULL;
      OSStatus status = SecItemAdd((__bridge CFDictionaryRef)probe, &result);
      if (status != errSecSuccess) return status;

      NSDictionary *attributes = CFBridgingRelease(result);
      NSDictionary *cleanup = @{
        (__bridge id)kSecValuePersistentRef: attributes[(__bridge id)kSecValuePersistentRef],
        (__bridge id)kSecUseDataProtectionKeychain: @YES,
      };
      status = SecItemDelete((__bridge CFDictionaryRef)cleanup);
      if (status != errSecSuccess && status != errSecItemNotFound) return status;
      cachedDefaultAccessGroup = attributes[(__bridge id)kSecAttrAccessGroup];
      if (!cachedDefaultAccessGroup) return errSecMissingEntitlement;
    }
    *group = cachedDefaultAccessGroup;
    return errSecSuccess;
  }
}

// A setter can now leave other clients' items alongside ours. Prefer its exact
// scope, then use the historical lookup for items stored only by a native client.
static OSStatus copyCredential(NSDictionary *query, CFTypeRef *result)
{
  NSMutableDictionary *preferred = [query mutableCopy];
  NSString *server = query[(__bridge id)kSecAttrServer];
  if (server) [preferred addEntriesFromDictionary:internetPasswordIdentity(server)];

  if (@available(macOS 10.15, *)) {
    preferred[(__bridge id)kSecUseDataProtectionKeychain] = @YES;
    if (!query[(__bridge id)kSecAttrAccessGroup]) {
      NSString *group;
      @synchronized (RNKeychainManager.class) {
        group = cachedDefaultAccessGroup;
      }
      if (!group) {
        // A cold read only needs to discover the default group when there are
        // competing groups. Request metadata so this never reads their passwords.
        NSMutableDictionary *metadata = [preferred mutableCopy];
        [metadata removeObjectForKey:(__bridge id)kSecReturnData];
        metadata[(__bridge id)kSecMatchLimit] = (__bridge id)kSecMatchLimitAll;
        CFTypeRef matches = NULL;
        OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)metadata, &matches);
        if (status == errSecItemNotFound) return SecItemCopyMatching((__bridge CFDictionaryRef)query, result);
        if (status != errSecSuccess) return status;
        NSArray *items = CFBridgingRelease(matches);
        NSSet *groups = [NSSet setWithArray:[items valueForKey:(__bridge id)kSecAttrAccessGroup]];
        if (groups.count > 1) {
          status = defaultAccessGroup(&group);
          if (status != errSecSuccess) return status;
        }
      }
      if (group) preferred[(__bridge id)kSecAttrAccessGroup] = group;
    }
  }

  OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)preferred, result);
  if (status == errSecItemNotFound && ![preferred isEqualToDictionary:query]) {
    status = SecItemCopyMatching((__bridge CFDictionaryRef)query, result);
  }
  return status;
}

- (void)upsertKeychainEntry:(NSDictionary *)identity
                   username:(NSString *)username
                   password:(NSString *)password
                    options:(NSDictionary *)options
                   resolver:(RCTPromiseResolveBlock)resolve
                   rejecter:(RCTPromiseRejectBlock)reject
{
  NSMutableDictionary *changes = [@{
    (__bridge id)kSecAttrAccount: username,
    (__bridge id)kSecValueData: [password dataUsingEncoding:NSUTF8StringEncoding],
  } mutableCopy];
  CFStringRef accessible = accessibleValue(options);
  SecAccessControlCreateFlags accessControl = accessControlValue(options);
  if (accessControl) {
#if TARGET_OS_IOS || TARGET_OS_VISION
    NSError *authError = nil;
    if (![[LAContext new] canEvaluatePolicy:LAPolicyDeviceOwnerAuthentication error:&authError]) {
      return rejectWithError(reject, authError ?: [NSError errorWithDomain:@"RNKeychainManager" code:-1 userInfo:@{NSLocalizedDescriptionKey: @"Authentication policy cannot be evaluated."}]);
    }
#endif
    CFErrorRef error = NULL;
    SecAccessControlRef control = SecAccessControlCreateWithFlags(NULL, accessible, accessControl, &error);
    if (!control) return rejectWithError(reject, CFBridgingRelease(error));
    changes[(__bridge id)kSecAttrAccessControl] = CFBridgingRelease(control);
  } else {
    changes[(__bridge id)kSecAttrAccessible] = (__bridge id)accessible;
  }

  NSMutableDictionary *query = [identity mutableCopy];
  query[(__bridge id)kSecAttrSynchronizable] = (__bridge id)cloudSyncValue(options);
  NSString *group = accessGroupValue(options);
  if (@available(macOS 10.15, *)) {
    query[(__bridge id)kSecUseDataProtectionKeychain] = @YES;
    if (!group) {
      OSStatus status = defaultAccessGroup(&group);
      if (status != errSecSuccess) {
        return rejectWithError(reject, [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil]);
      }
    }
  }
  if (group) query[(__bridge id)kSecAttrAccessGroup] = group;
#if !TARGET_OS_TV && !TARGET_OS_WATCH
  NSString *prompt = authenticationPromptValue(options);
  if (prompt.length) {
    LAContext *context = [LAContext new];
    context.localizedReason = prompt;
    query[(__bridge id)kSecUseAuthenticationContext] = context;
  }
#endif

  // Account is mutable: the API identifies a credential by its service or server.
  OSStatus status = SecItemUpdate((__bridge CFDictionaryRef)query, (__bridge CFDictionaryRef)changes);
  if (status == errSecItemNotFound) {
    NSMutableDictionary *item = [query mutableCopy];
    [item addEntriesFromDictionary:changes];
    status = SecItemAdd((__bridge CFDictionaryRef)item, NULL);
    if (status == errSecDuplicateItem) {
      // A concurrent writer inserted this exact account after the update missed.
      query[(__bridge id)kSecAttrAccount] = username;
      status = SecItemUpdate((__bridge CFDictionaryRef)query, (__bridge CFDictionaryRef)changes);
    }
  }
  if (status != errSecSuccess) {
    return rejectWithError(reject, [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil]);
  }
  return resolve(@{@"service": serviceValue(options), @"storage": @"keychain"});
}

- (void)hasCredentialsWithSecClass:(CFTypeRef)secClass
                           options:(NSDictionary *)options
                           resolver:(RCTPromiseResolveBlock)resolve
                           rejecter:(RCTPromiseRejectBlock)reject
{
  CFBooleanRef cloudSync = cloudSyncValue(options);
  NSString *accessGroup = accessGroupValue(options);
  NSMutableDictionary *queryParts = [[NSMutableDictionary alloc] init];
  queryParts[(__bridge NSString *)kSecClass] = (__bridge id)(secClass),
  queryParts[(__bridge NSString *)kSecMatchLimit] = (__bridge NSString *)kSecMatchLimitOne;
  queryParts[(__bridge NSString *)kSecAttrSynchronizable] = (__bridge id)(cloudSync);

  if (accessGroup != nil) {
    queryParts[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }

  if (secClass == kSecClassInternetPassword) {
    queryParts[(__bridge NSString *)kSecAttrServer] = serverValue(options);
  } else {
    queryParts[(__bridge NSString *)kSecAttrService] = serviceValue(options);
  }

  if (@available(iOS 9, *)) {
    queryParts[(__bridge NSString *)kSecUseAuthenticationUI] = (__bridge NSString *)kSecUseAuthenticationUIFail;
  }

  NSDictionary *query = [queryParts copy];

  // Perform the keychain query
  OSStatus osStatus = SecItemCopyMatching((__bridge CFDictionaryRef)query, nil);

  switch (osStatus) {
    case noErr:
    case errSecInteractionNotAllowed:
      return resolve(@(YES));

    case errSecItemNotFound:
      return resolve(@(NO));
  }

  NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
  return rejectWithError(reject, error);
}

- (OSStatus)deletePasswordsForOptions:(NSDictionary *)options
{
  NSString *service = serviceValue(options);
  CFBooleanRef cloudSync = cloudSyncValue(options);
  NSString *accessGroup = accessGroupValue(options);

  NSMutableDictionary *query = [@{
    (__bridge NSString *)kSecClass: (__bridge id)(kSecClassGenericPassword),
    (__bridge NSString *)kSecAttrService: service,
    (__bridge NSString *)kSecAttrSynchronizable: (__bridge id)cloudSync,
    (__bridge NSString *)kSecReturnAttributes: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecReturnData: (__bridge id)kCFBooleanFalse
  } mutableCopy];

  if (accessGroup != nil) {
    query[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }

  return SecItemDelete((__bridge CFDictionaryRef) query);
}

- (OSStatus)deleteCredentialsForServer:(NSString *)server withOptions:(NSDictionary * __nullable)options
{
  CFBooleanRef cloudSync = cloudSyncValue(options);
  NSString *accessGroup = accessGroupValue(options);
  NSMutableDictionary *query = [@{
    (__bridge NSString *)kSecClass: (__bridge id)(kSecClassInternetPassword),
    (__bridge NSString *)kSecAttrServer: server,
    (__bridge NSString *)kSecAttrSynchronizable: (__bridge id)(cloudSync),
    (__bridge NSString *)kSecReturnAttributes: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecReturnData: (__bridge id)kCFBooleanFalse
  } mutableCopy];

  if (accessGroup != nil) {
    query[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }

  return SecItemDelete((__bridge CFDictionaryRef) query);
}

-(NSArray<NSString*>*)getAllServicesForSecurityClasses:(NSArray *)secItemClasses withOptions:(NSDictionary * __nullable)options
{
  NSMutableDictionary *query = [NSMutableDictionary dictionaryWithObjectsAndKeys:
                                (__bridge id)kCFBooleanTrue, (__bridge id)kSecReturnAttributes,
                                (__bridge id)kSecMatchLimitAll, (__bridge id)kSecMatchLimit,
                                nil];
  if ([options[@"skipUIAuth"] boolValue]) {
    [query setObject:(__bridge id)kSecUseAuthenticationUISkip forKey:(__bridge id)kSecUseAuthenticationUI];
  }
  NSMutableArray<NSString*> *services = [NSMutableArray<NSString*> new];
  for (id secItemClass in secItemClasses) {
    [query setObject:secItemClass forKey:(__bridge id)kSecClass];
    NSArray *result = nil;
    CFTypeRef resultRef = NULL;
    OSStatus osStatus = SecItemCopyMatching((__bridge CFDictionaryRef)query, (CFTypeRef*)&resultRef);
    if (osStatus != noErr && osStatus != errSecItemNotFound) {
      NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
      @throw error;
    } else if (osStatus != errSecItemNotFound) {
      result = (__bridge NSArray*)(resultRef);
      if (result != NULL) {
        for (id entry in result) {
          NSString *service = [entry objectForKey:(__bridge NSString *)kSecAttrService];
          [services addObject:service];
        }
      }
    }
  }

  return services;
}

#pragma mark - RNKeychain

#if TARGET_OS_IOS || TARGET_OS_VISION
RCT_EXPORT_METHOD(canCheckAuthentication:(NSDictionary * __nullable)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  LAPolicy policyToEvaluate = authPolicy(options);

  NSError *aerr = nil;
  BOOL canBeProtected = [[LAContext new] canEvaluatePolicy:policyToEvaluate error:&aerr];

  if (aerr) {
    return resolve(@(NO));
  } else {
    return resolve(@(canBeProtected));
  }
}
#endif

#if TARGET_OS_IOS
RCT_EXPORT_METHOD(isPasscodeAuthAvailable:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSError *aerr = nil;
  LAContext *context = [LAContext new];
  BOOL canBeProtected = [context canEvaluatePolicy:LAPolicyDeviceOwnerAuthentication error:&aerr];

  if (!aerr && canBeProtected) {
    return resolve(@(YES));
  }

  return resolve(@(NO));
}
#endif

#if TARGET_OS_IOS || TARGET_OS_VISION
RCT_EXPORT_METHOD(getSupportedBiometryType:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSError *aerr = nil;
  LAContext *context = [LAContext new];
  BOOL canBeProtected = [context canEvaluatePolicy:LAPolicyDeviceOwnerAuthenticationWithBiometrics error:&aerr];

  if (!aerr && canBeProtected) {
    #if TARGET_OS_VISION
      if (context.biometryType == LABiometryTypeOpticID) {
        return resolve(kBiometryTypeOpticID);
      }
    #endif
    if (@available(iOS 11, *)) {
      if (context.biometryType == LABiometryTypeFaceID) {
        return resolve(kBiometryTypeFaceID);
      }
    }
    if (context.biometryType == LABiometryTypeTouchID) {
      return resolve(kBiometryTypeTouchID);
    }
  }

  return resolve([NSNull null]);
}
#endif

RCT_EXPORT_METHOD(setGenericPasswordForOptions:(NSDictionary *)options
                  username:(NSString *)username
                  password:(NSString *)password
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSDictionary *identity = @{
    (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
    (__bridge id)kSecAttrService: serviceValue(options),
  };
  [self upsertKeychainEntry:identity username:username password:password options:options resolver:resolve rejecter:reject];
}

RCT_EXPORT_METHOD(getGenericPasswordForOptions:(NSDictionary * __nullable)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSString *service = serviceValue(options);
  NSString *authenticationPrompt = authenticationPromptValue(options);
  CFBooleanRef cloudSync = cloudSyncValue(options);
  NSString *accessGroup = accessGroupValue(options);

  NSMutableDictionary *query = [@{
    (__bridge NSString *)kSecClass: (__bridge id)(kSecClassGenericPassword),
    (__bridge NSString *)kSecAttrService: service,
    (__bridge NSString *)kSecAttrSynchronizable: (__bridge id)(cloudSync),
    (__bridge NSString *)kSecReturnAttributes: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecReturnData: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecMatchLimit: (__bridge NSString *)kSecMatchLimitOne,
    (__bridge NSString *)kSecUseOperationPrompt: authenticationPrompt
  } mutableCopy];

  if (accessGroup != nil) {
    query[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }

  // Look up the service in the keychain and resolve the promise.
  void (^performLookup)(void) = ^{
    NSDictionary *found = nil;
    CFTypeRef foundTypeRef = NULL;
    OSStatus osStatus = copyCredential(query, &foundTypeRef);

    if (osStatus != noErr && osStatus != errSecItemNotFound) {
      NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
      return rejectWithError(reject, error);
    }

    found = (__bridge NSDictionary*)(foundTypeRef);
    if (!found) {
      return resolve(@(NO));
    }

    // Found
    NSString *username = (NSString *) [found objectForKey:(__bridge id)(kSecAttrAccount)];
    NSString *password = [[NSString alloc] initWithData:[found objectForKey:(__bridge id)(kSecValueData)] encoding:NSUTF8StringEncoding];

    CFRelease(foundTypeRef);
    NSMutableDictionary* result = [@{@"storage": @"keychain"} mutableCopy];
    if (service) {
        result[@"service"] = service;
    }
    if (username) {
        result[@"username"] = username;
    }
    if (password) {
        result[@"password"] = password;
    }
    return resolve([result copy]);
  };

#if TARGET_OS_IOS || TARGET_OS_VISION
  // When AUTHENTICATION_FRESHNESS.REQUIRE_FRESH is requested, force a fresh
  // device-owner authentication before the lookup. This is required because an
  // item protected only by the device passcode is returned silently by
  // SecItemCopyMatching while the device is unlocked (no prompt), and because
  // biometric reuse (touchIDAuthenticationAllowableReuseDuration) would
  // otherwise skip the prompt. Evaluating the policy on a dedicated LAContext
  // with a zero reuse duration guarantees a prompt; passing that context via
  // kSecUseAuthenticationContext lets the just-granted authorization satisfy
  // the read without a second prompt.
  if ([options[kAuthenticationFreshness] isEqualToString:kAuthenticationFreshnessRequireFresh]) {
    LAContext *authContext = [LAContext new];
    authContext.touchIDAuthenticationAllowableReuseDuration = 0;
    [authContext evaluatePolicy:authPolicy(options)
                localizedReason:authenticationPrompt
                          reply:^(BOOL success, NSError * _Nullable authError) {
      if (!success) {
        return rejectWithError(reject, authError ?: [NSError errorWithDomain:NSOSStatusErrorDomain code:errSecUserCanceled userInfo:nil]);
      }
      query[(__bridge NSString *)kSecUseAuthenticationContext] = authContext;
      performLookup();
    }];
    return;
  }
#endif

  performLookup();
}

RCT_EXPORT_METHOD(resetGenericPasswordForOptions:(NSDictionary *)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{

  OSStatus osStatus = [self deletePasswordsForOptions:options];

  if (osStatus != noErr && osStatus != errSecItemNotFound) {
    NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
    return rejectWithError(reject, error);
  }

  return resolve(@(YES));
}

RCT_EXPORT_METHOD(setInternetCredentialsForServer:(NSString *)server
                  username:(NSString*)username
                  password:(NSString*)password
                  options:(NSDictionary *)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSDictionary *identity = internetPasswordIdentity(server);
  [self upsertKeychainEntry:identity username:username password:password options:options resolver:resolve rejecter:reject];
}

RCT_EXPORT_METHOD(hasInternetCredentialsForOptions:(NSDictionary *)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  [self hasCredentialsWithSecClass:kSecClassInternetPassword
                           options:options
                           resolver:resolve
                           rejecter:reject];
}

RCT_EXPORT_METHOD(hasGenericPasswordForOptions:(NSDictionary *)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  [self hasCredentialsWithSecClass:kSecClassGenericPassword
                           options:options
                           resolver:resolve
                           rejecter:reject];
}

RCT_EXPORT_METHOD(getInternetCredentialsForServer:(NSString *)server
                  options:(NSDictionary * __nullable)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  CFBooleanRef cloudSync = cloudSyncValue(options);
  NSString *authenticationPrompt = authenticationPromptValue(options);
  NSString *accessGroup = accessGroupValue(options);

  NSMutableDictionary *query = [@{
    (__bridge NSString *)kSecClass: (__bridge id)(kSecClassInternetPassword),
    (__bridge NSString *)kSecAttrServer: server,
    (__bridge NSString *)kSecReturnAttributes: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecAttrSynchronizable: (__bridge id)(cloudSync),
    (__bridge NSString *)kSecReturnData: (__bridge id)kCFBooleanTrue,
    (__bridge NSString *)kSecMatchLimit: (__bridge NSString *)kSecMatchLimitOne,
    (__bridge NSString *)kSecUseOperationPrompt: authenticationPrompt
  } mutableCopy];

  if (accessGroup != nil) {
    query[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }

  // Look up server in the keychain
  NSDictionary *found = nil;
  CFTypeRef foundTypeRef = NULL;
  OSStatus osStatus = copyCredential(query, &foundTypeRef);

  if (osStatus != noErr && osStatus != errSecItemNotFound) {
    NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
    return rejectWithError(reject, error);
  }

  found = (__bridge NSDictionary*)(foundTypeRef);
  if (!found) {
    return resolve(@(NO));
  }

  // Found
  NSString *username = (NSString *) [found objectForKey:(__bridge id)(kSecAttrAccount)];
  NSString *password = [[NSString alloc] initWithData:[found objectForKey:(__bridge id)(kSecValueData)] encoding:NSUTF8StringEncoding];

  CFRelease(foundTypeRef);
  return resolve(@{
    @"server": server,
    @"username": username,
    @"password": password,
    @"storage": @"keychain"
  });

}

RCT_EXPORT_METHOD(resetInternetCredentialsForOptions:(NSDictionary *)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSString *server = serverValue(options);
  OSStatus osStatus = [self deleteCredentialsForServer:server withOptions:options];
  if (osStatus != noErr && osStatus != errSecItemNotFound) {
    NSError *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:osStatus userInfo:nil];
    return rejectWithError(reject, error);
  }

  return resolve(@(YES));
}

#if (TARGET_OS_IOS || TARGET_OS_VISION) && !TARGET_OS_UIKITFORMAC
RCT_EXPORT_METHOD(requestSharedWebCredentials:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject)
{
  SecRequestSharedWebCredential(NULL, NULL, ^(CFArrayRef credentials, CFErrorRef error) {
    if (error != NULL) {
      NSError *nsError = (__bridge NSError *)error;
      return reject([NSString stringWithFormat:@"%li", (long)nsError.code], nsError.description, nil);
    }

    if (CFArrayGetCount(credentials) > 0) {
      CFDictionaryRef credentialDict = static_cast<CFDictionaryRef>(CFArrayGetValueAtIndex(credentials, 0));
      NSString *server = (__bridge NSString *)CFDictionaryGetValue(credentialDict, kSecAttrServer);
      NSString *username = (__bridge NSString *)CFDictionaryGetValue(credentialDict, kSecAttrAccount);
      NSString *password = (__bridge NSString *)CFDictionaryGetValue(credentialDict, kSecSharedPassword);

      return resolve(@{
        @"server": server,
        @"username": username,
        @"password": password,
        @"storage": @"keychain"
      });
    }
    return resolve(@(NO));
  });
}


RCT_EXPORT_METHOD(setSharedWebCredentialsForServer:(NSString *)server
                  username:(NSString *)username
                  password:(NSString *)password
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  SecAddSharedWebCredential(
    (__bridge CFStringRef)server,
    (__bridge CFStringRef)username,
    (__bridge CFStringRef)password,
    ^(CFErrorRef error)
  {

    if (error != NULL) {
      NSError *nsError = (__bridge NSError *)error;
      return reject([NSString stringWithFormat:@"%li", (long)nsError.code], nsError.description, nil);
    }

    resolve(@(YES));
  });
}
#endif

RCT_EXPORT_METHOD(getAllInternetCredentialServers:(NSDictionary * __nullable)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  NSMutableDictionary *query = [@{
    (__bridge NSString *)kSecClass: (__bridge id)kSecClassInternetPassword,
    (__bridge NSString *)kSecReturnAttributes: @YES,
    (__bridge NSString *)kSecMatchLimit: (__bridge id)kSecMatchLimitAll,
    (__bridge NSString *)kSecAttrSynchronizable: (__bridge id)cloudSyncValue(options),
  } mutableCopy];
  NSString *accessGroup = accessGroupValue(options);
  if (accessGroup != nil) {
    query[(__bridge NSString *)kSecAttrAccessGroup] = accessGroup;
  }
  if (options[@"skipUIAuth"] == nil || [options[@"skipUIAuth"] boolValue]) {
    query[(__bridge NSString *)kSecUseAuthenticationUI] = (__bridge id)kSecUseAuthenticationUISkip;
  }

  CFTypeRef resultRef = NULL;
  OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &resultRef);
  // Transfer ownership before every return, including errors and no matches.
  NSArray *items = CFBridgingRelease(resultRef);
  if (status == errSecItemNotFound) {
    return resolve(@[]);
  }
  if (status != errSecSuccess) {
    return rejectWithError(reject, [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil]);
  }

  NSMutableOrderedSet<NSString *> *servers = [NSMutableOrderedSet orderedSet];
  for (NSDictionary *item in items) {
    NSString *server = item[(__bridge NSString *)kSecAttrServer];
    if ([server isKindOfClass:[NSString class]]) {
      [servers addObject:server];
    }
  }
  return resolve(servers.array);
}

RCT_EXPORT_METHOD(getAllGenericPasswordServices:(NSDictionary * __nullable)options
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
  @try {
    NSArray *secItemClasses = [NSArray arrayWithObjects:
                              (__bridge id)kSecClassGenericPassword,
                              nil];
    NSArray *services = [self getAllServicesForSecurityClasses:secItemClasses withOptions:options];
    return resolve(services);
  } @catch (NSError *nsError) {
    return rejectWithError(reject, nsError);
  }
}

- (std::shared_ptr<facebook::react::TurboModule>)getTurboModule:(const facebook::react::ObjCTurboModule::InitParams &)params {
    return std::make_shared<facebook::react::NativeKeychainManagerSpecJSI>(params);
}

@end
